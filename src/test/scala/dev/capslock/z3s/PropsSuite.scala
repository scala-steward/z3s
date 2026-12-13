package dev.capslock.z3s

import cats.effect.{ IO, Ref, Resource }
import cats.syntax.all.*
import dev.capslock.z3s.ops.{ BackupOptions, Ops, PropsAction, PropsMode, PropsOptions, PropsOutput, PropsRow, RestoreOptions }
import dev.capslock.z3s.ops.props.{ Props, PropsTarget }
import java.nio.file.{ Files, Path }
import scala.jdk.CollectionConverters.*


/** zfsとS3をフェイクに置き換え、props show・plan・applyを確かめる */
class PropsSuite extends IOSpec:
  val dataset = "tank/data"
  val target = "pool/r"
  val mode = SendMode.Plain(Compression.None, Encryption.None)

  val snapshots = List(
    Snapshot(s"$dataset@daily-1", 101, 10),
    Snapshot(s"$dataset@daily-2", 102, 20),
    Snapshot(s"$dataset@daily-3", 103, 30),
  )

  def local(v: String) = PropertyValue(v, "local")

  /** 送信時のプロパティ。snapshotPropertiesはdaily-2とdaily-3にのみ付ける */
  val sentProps: Map[String, Map[String, PropertyValue]] = Map(
    dataset -> Map(
      "compression" -> local("zstd"),
      "atime" -> local("off"),
      "mountpoint" -> local("/srv/data"),
      "com.example:note" -> local("hello"),
    ),
    s"$dataset@daily-2" -> Map("com.example:snap" -> local("two")),
    s"$dataset@daily-3" -> Map("com.example:snap" -> local("three")),
  )

  final class Recorder(
      val rows: Ref[IO, List[PropsRow]],
      val texts: Ref[IO, List[String]],
      val warns: Ref[IO, List[String]],
  ) extends PropsOutput:
    def row(r: PropsRow): IO[Unit] = rows.update(_ :+ r)
    def text(s: String): IO[Unit] = texts.update(_ :+ s)
    def warn(s: String): IO[Unit] = warns.update(_ :+ s)

  final case class Env(zfs: FakeZfs, store: InMemoryStore, ops: Ops, out: Recorder, stateDir: Path)

  def common(dryRun: Boolean = false, ds: String = dataset) = Common(
    "bucket",
    "backups/",
    ds,
    None,
    dryRun = dryRun,
    concurrency = 2,
  )

  val tempDir: Resource[IO, Path] = Resource.make(
    IO.blocking(Files.createTempDirectory("z3s-props"))
  )(
    d =>
      IO.blocking(Files.walk(d).iterator.asScala.toList.reverse.foreach(Files.delete))
  )

  /** daily-1をfull、daily-3までをincrementalで送り、pool/rに復元した状態を作る */
  def restored(dryRun: Boolean = false): Resource[IO, Env] =
    tempDir.evalMap: dir =>
      for
        ds <- Ref.of[IO, Map[String, List[Snapshot]]](Map(dataset -> snapshots))
        zfs = FakeZfs(ds, 1000)
        store = InMemoryStore()
        _ <- zfs.props.set(sentProps)
        setup = Ops(common(), zfs, store)
        _ <- setup.backup(BackupOptions(true, Some("daily-1"), mode, None))
        _ <- setup.backup(BackupOptions(false, Some("daily-3"), mode, None))
        _ <- setup.restore(RestoreOptions("daily-3", Some(target), false, None))
        // 受信した直後の復元先の値
        _ <- zfs.props.update(
          _.updated(
            target,
            Map(
              "compression" -> PropertyValue("on", "default"),
              "atime" -> local("off"),
              "mountpoint" -> PropertyValue("/pool/r", "default"),
            ),
          )
        )
        out <- (Ref.of[IO, List[PropsRow]](Nil), Ref.of[IO, List[String]](
          Nil
        ), Ref.of[IO, List[String]](Nil)).mapN(Recorder(_, _, _))
      yield Env(zfs, store, Ops(common(dryRun), zfs, store), out, dir)

  def opts(e: Env, recursive: Boolean = false) = PropsOptions(
    "daily-3",
    Some(target),
    stateDir = Some(e.stateDir),
    recursive = recursive,
  )

  def summary(rows: List[PropsRow]): List[(String, String, String)] = rows.map(r =>
    (r.action.label, r.dataset, r.property)
  )

  def logFiles(e: Env): IO[List[Path]] =
    IO.blocking:
      val dir = e.stateDir.resolve("props-apply")
      if Files.exists(dir) then Files.list(dir).iterator.asScala.toList else Nil

  val expectedPlan = List(
    ("same", target, "atime"),
    ("set", target, "com.example:note"),
    ("set", target, "compression"),
    ("exclude", target, "mountpoint"),
    ("set", s"$target@daily-2", "com.example:snap"),
    ("set", s"$target@daily-3", "com.example:snap"),
  )

  test("plan classifies the recorded properties without running zfs set"):
    restored().use: e =>
      for
        _ <- e.ops.props(PropsMode.Plan, opts(e), e.out)
        rows <- e.out.rows.get
        sets <- e.zfs.sets.get
        logs <- logFiles(e)
      yield
        summary(rows) should ===(expectedPlan)
        sets should ===(Nil)
        logs should ===(Nil)
        val compression = rows.find(_.property == "compression").get
        compression.old should ===(Some(PropertyValue("on", "default")))
        compression.recorded should ===(local("zstd"))
        compression.backup.key should ===(s"backups/$dataset@daily-3")
        // ローカルのOpenZFSが返さないプロパティは、oldを持たずにsetになる
        rows.find(_.property == "com.example:note").get.old should ===(None)

  test("apply sets the recorded values and writes every row to a log file"):
    restored().use: e =>
      for
        _ <- e.ops.props(PropsMode.Apply, opts(e), e.out)
        rows <- e.out.rows.get
        sets <- e.zfs.sets.get
        warns <- e.out.warns.get
        logs <- logFiles(e)
        lines <- IO.blocking(Files.readAllLines(logs.head).asScala.toList)
      yield
        summary(rows) should ===(expectedPlan)
        sets should ===(
          List(
            (target, "com.example:note", "hello"),
            (target, "compression", "zstd"),
            (s"$target@daily-2", "com.example:snap", "two"),
            (s"$target@daily-3", "com.example:snap", "three"),
          )
        )
        logs.size should ===(1)
        logs.head.getFileName.toString should fullyMatch regex """\d{8}T\d{6}Z-[a-z0-9]{5}\.jsonl"""
        warns.head should ===(s"log file: ${logs.head}")
        lines should ===(rows.map(_.json))

  test("a second plan after apply shows every set property as same"):
    restored().use: e =>
      for
        _ <- e.ops.props(PropsMode.Apply, opts(e), e.out)
        _ <- e.out.rows.set(Nil)
        _ <- e.ops.props(PropsMode.Plan, opts(e), e.out)
        rows <- e.out.rows.get
      yield rows.map(_.action).toSet should ===(Set(PropsAction.Same, PropsAction.Exclude))

  test("--include and --exclude override the default exclusions"):
    restored().use: e =>
      val o = opts(e).copy(
        include = Set("mountpoint"),
        exclude = Set("compression"),
      )
      e.ops.props(PropsMode.Plan, o, e.out) *> e.out.rows.get.map: rows =>
        rows.find(_.property == "mountpoint").get.action should ===(PropsAction.Set)
        rows.find(_.property == "compression").get.action should ===(PropsAction.Exclude)

  test("a failed zfs set is followed by a failed row, and the others are still set"):
    restored().use: e =>
      for
        _ <- e.zfs.failingSetProps.set(Map("compression" -> "cannot set property"))
        result <- e.ops.props(PropsMode.Apply, opts(e), e.out).attempt
        rows <- e.out.rows.get
        sets <- e.zfs.sets.get
        warns <- e.out.warns.get
      yield
        result.left.value shouldBe a[Z3SError.Runtime]
        summary(rows).filter(_._3 == "compression") should ===(
          List(("set", target, "compression"), ("failed", target, "compression"))
        )
        rows.find(_.action == PropsAction.Failed).get.error should ===(Some("cannot set property"))
        sets.size should ===(3)
        warns.exists(_.startsWith("failed to set 1 property(ies):")) should ===(true)

  test("dry-run apply behaves like plan"):
    restored(
      dryRun = true
    ).use: e =>
      for
        _ <- e.ops.props(PropsMode.Apply, opts(e), e.out)
        rows <- e.out.rows.get
        sets <- e.zfs.sets.get
        logs <- logFiles(e)
      yield
        summary(rows) should ===(expectedPlan)
        sets should ===(Nil)
        logs should ===(Nil)

  test("a missing target snapshot is skipped with a warning"):
    restored().use: e =>
      for
        _ <- e.zfs.datasets.update(m =>
          m.updated(target, m(target).filterNot(_.shortName == "daily-2"))
        )
        _ <- e.ops.props(PropsMode.Plan, opts(e), e.out)
        rows <- e.out.rows.get
        warns <- e.out.warns.get
      yield
        rows.exists(_.dataset == s"$target@daily-2") should ===(false)
        warns.exists(_.contains(s"$target@daily-2 does not exist")) should ===(true)

  test("a target that cannot be read is reported, the rest is compared, and the exit code is 1"):
    restored().use: e =>
      for
        _ <- e.zfs.failingGets.set(Set(target))
        result <- e.ops.props(PropsMode.Plan, opts(e), e.out).attempt
        rows <- e.out.rows.get
      yield
        result.left.value.asInstanceOf[Z3SError].exitCode should ===(1)
        rows.map(_.dataset).distinct should ===(List(s"$target@daily-2", s"$target@daily-3"))

  test("a missing target dataset fails with exit code 1"):
    restored().use: e =>
      e.ops
        .props(
          PropsMode.Plan,
          opts(e).copy(
            target = Some("pool/none")
          ),
          e.out,
        )
        .attempt
        .map(_.left.value.asInstanceOf[Z3SError].exitCode should ===(1))

  test("backups without recorded properties are skipped with a warning"):
    val entry =
      IndexEntry("k", Header(s"$dataset@daily-1", 101, 10, None, mode, 0, "t", "v"), 0, "e", "u")
    Ref.of[IO, List[String]](Nil).flatMap: warns =>
      Props
        .targets(List(entry), target, Set("daily-1"), s => warns.update(_ :+ s))
        .flatMap(ts => warns.get.map(ts -> _))
        .map: (ts, ws) =>
          ts should ===(Nil)
          ws.size should ===(2)

  test("an empty map of recorded properties sets nothing and warns nothing"):
    val entry = IndexEntry(
      "k",
      Header(
        s"$dataset@daily-1",
        101,
        10,
        None,
        mode,
        0,
        "t",
        "v",
        properties = Some(Map.empty),
        snapshotProperties = Some(Map.empty),
      ),
      0,
      "e",
      "u",
    )
    Ref.of[IO, List[String]](Nil).flatMap: warns =>
      Props
        .targets(List(entry), target, Set("daily-1"), s => warns.update(_ :+ s))
        .flatMap(ts => warns.get.map(ts -> _))
        .map(_ should ===((List.empty[PropsTarget], List.empty[String])))

  test("show prints the header keys as JSON"):
    restored().use: e =>
      e.ops.props(
        PropsMode.Show,
        PropsOptions(
          "daily-2",
          json = true,
        ),
        e.out,
      ) *>
        e.out.texts.get.map: texts =>
          texts should ===(
            List(
              """{"zfsVersion":{"userland":"zfs-2.2.6-1","kernel":"zfs-kmod-2.2.6-1"},""" +
                """"properties":{"atime":{"value":"off","source":"local"},""" +
                """"com.example:note":{"value":"hello","source":"local"},""" +
                """"compression":{"value":"zstd","source":"local"},""" +
                """"mountpoint":{"value":"/srv/data","source":"local"}},""" +
                """"snapshotProperties":{"com.example:snap":{"value":"two","source":"local"}}}"""
            )
          )

  test("show fails for a snapshot that is not in the index"):
    restored().use: e =>
      e.ops
        .props(PropsMode.Show, PropsOptions("daily-9"), e.out)
        .attempt
        .map(_.left.value.getMessage should include("not found in the index"))

  test("a JSON line follows the specified format"):
    IO:
      jsonLine

  private def jsonLine =
    val row = PropsRow(
      PropsAction.Failed,
      "pool/r",
      "compression",
      Some(PropertyValue("on", "default")),
      local("zstd"),
      ops.props.BackupRef("backups/tank/data@daily-3", "2026-11-25T00:00:00Z"),
      Some("err \"x\""),
    )
    row.json should ===(
      """{"action":"failed","dataset":"pool/r","property":"compression",""" +
        """"old":{"value":"on","source":"default"},"recorded":{"value":"zstd","source":"local"},""" +
        """"backup":{"key":"backups/tank/data@daily-3","createdAt":"2026-11-25T00:00:00Z"},""" +
        """"error":"err \"x\""}"""
    )
    row.copy(
      old = None,
      error = None,
    ).json should not include "\"old\""

  test("recursive plan compares each dataset with the target at the same relative path"):
    tempDir.use: dir =>
      val child = s"$dataset/db"
      val childSnaps = List(Snapshot(s"$child@daily-3", 303, 30))
      for
        ds <- Ref.of[IO, Map[String, List[Snapshot]]](
          Map(dataset -> snapshots.drop(2), child -> childSnaps)
        )
        zfs = FakeZfs(ds, 100)
        store = InMemoryStore()
        _ <- zfs.props.set(
          Map(dataset -> Map("atime" -> local("off")), child -> Map("recordsize" -> local("16384")))
        )
        setup = Ops(common(), zfs, store)
        _ <- setup.backup(
          BackupOptions(
            true,
            Some("daily-3"),
            mode,
            None,
            recursive = true,
          )
        )
        _ <- setup.restore(
          RestoreOptions(
            "daily-3",
            Some(target),
            false,
            None,
            recursive = true,
          )
        )
        out <- (Ref.of[IO, List[PropsRow]](Nil), Ref.of[IO, List[String]](
          Nil
        ), Ref.of[IO, List[String]](Nil)).mapN(Recorder(_, _, _))
        _ <- Ops(common(), zfs, store).props(
          PropsMode.Apply,
          PropsOptions(
            "daily-3",
            Some(target),
            recursive = true,
            stateDir = Some(dir),
          ),
          out,
        )
        rows <- out.rows.get
      yield summary(rows) should ===(
        List(("set", target, "atime"), ("set", s"$target/db", "recordsize"))
      )

  test("recursive show maps each dataset to its header keys"):
    restored().use: e =>
      e.ops.props(
        PropsMode.Show,
        PropsOptions(
          "daily-3",
          json = true,
          recursive = true,
        ),
        e.out,
      ) *>
        e.out.texts.get.map(_.head should startWith(s"""{"$dataset":{"zfsVersion":"""))
end PropsSuite
