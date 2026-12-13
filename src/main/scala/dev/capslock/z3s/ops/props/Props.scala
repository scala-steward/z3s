package dev.capslock.z3s.ops.props

import cats.effect.{ IO, Resource }
import cats.syntax.all.*
import dev.capslock.z3s.*
import dev.capslock.z3s.ops.{ OpsContext, Tree }
import dev.capslock.z3s.ops.reindex.Reindex
import io.bullet.borer.{ Json, Writer }
import java.io.BufferedWriter
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{ FileAlreadyExistsException, Files, Path, StandardOpenOption }
import java.time.{ Instant, ZoneOffset }
import java.time.format.DateTimeFormatter
import java.util.concurrent.ThreadLocalRandom


enum PropsMode:
  case Show, Plan, Apply


final case class PropsOptions(
    snapshot: String,
    target: Option[String] = None,
    json: Boolean = false,
    include: Set[String] = Set.empty,
    exclude: Set[String] = Set.empty,
    refresh: Boolean = false,
    recursive: Boolean = false,
    /** props applyのログファイルを置く状態ディレクトリ */
    stateDir: Option[Path] = None,
):
  /** --includeは既定の除外と--excludeのどちらにも優先する。両方にあるプロパティは引数の検査で拒否する */
  def isExcluded(property: String): Boolean =
    !include.contains(property)
      && (exclude.contains(property) || Props.DefaultExcluded.contains(property))


enum PropsAction:
  case Set, Same, Exclude, Failed

  def label: String = this match
    case Set     => "set"
    case Same    => "same"
    case Exclude => "exclude"
    case Failed  => "failed"


/** 記録値を読んだバックアップ */
final case class BackupRef(key: String, createdAt: String)


/** 1つの復元先datasetか復元先スナップショットの、1つのプロパティの結果 */
final case class PropsRow(
    action: PropsAction,
    /** 復元先datasetか復元先スナップショットの名前 */
    dataset: String,
    property: String,
    /** 現在値。ローカルのOpenZFSがプロパティを実装していなければNone */
    old: Option[PropertyValue],
    recorded: PropertyValue,
    backup: BackupRef,
    error: Option[String] = None,
):
  def json: String = Json.encode(this)(using PropsRow.encoder).toUtf8String

  def text: String =
    def show(p: PropertyValue) = s"${p.value} (${p.source})"
    val change = s"${old.fold("(unsupported)")(show)} -> ${show(recorded)}"
    val suffix = error.fold("")(e => s": $e")
    s"${action.label.padTo(7, ' ')}  $dataset  $property  $change$suffix"

object PropsRow:
  private def writeValue(w: Writer, p: PropertyValue): Writer =
    w.writeMapStart()
    w.writeString("value").writeString(p.value)
    w.writeString("source").writeString(p.source)
    w.writeBreak()

  // borerのJSON出力は長さ付きのmapに対応しないため、不定長で書く
  val encoder: io.bullet.borer.Encoder[PropsRow] =
    io.bullet.borer.Encoder: (w, r) =>
      w.writeMapStart()
      w.writeString("action").writeString(r.action.label)
      w.writeString("dataset").writeString(r.dataset)
      w.writeString("property").writeString(r.property)
      r.old.foreach(o => writeValue(w.writeString("old"), o))
      writeValue(w.writeString("recorded"), r.recorded)
      w.writeString("backup").writeMapStart()
      w.writeString("key").writeString(r.backup.key)
      w.writeString("createdAt").writeString(r.backup.createdAt)
      w.writeBreak()
      r.error.foreach(e => w.writeString("error").writeString(e))
      w.writeBreak()
end PropsRow


/** props plan・applyの結果の出力先。rowは標準出力に、warnは標準エラー出力に出す */
trait PropsOutput:
  def row(r: PropsRow): IO[Unit]
  def text(s: String): IO[Unit]
  def warn(s: String): IO[Unit]

object PropsOutput:
  def std(json: Boolean): PropsOutput = new PropsOutput:
    def row(r: PropsRow): IO[Unit] = IO.println(if json then r.json else r.text)
    def text(s: String): IO[Unit] = IO.println(s)
    def warn(s: String): IO[Unit] = IO.consoleForIO.errorln(s)


/** 記録値を設定する1つの復元先datasetか復元先スナップショット */
final case class PropsTarget(name: String, recorded: Map[String, PropertyValue], entry: IndexEntry)


/** props plan・applyで、設定に失敗したプロパティと、zfs getなどに失敗した復元先の数 */
private[props] final case class PropsOutcome(failedSets: List[PropsRow], targetErrors: Int):
  def ++(o: PropsOutcome): PropsOutcome =
    PropsOutcome(failedSets ++ o.failedSets, targetErrors + o.targetErrors)

private[props] object PropsOutcome:
  val empty: PropsOutcome = PropsOutcome(Nil, 0)


/** props show・plan・applyサブコマンドを処理する。バックアップのヘッダに記録したプロパティを表示し、復元先と比較し、設定する */
private[ops] final class Props(ctx: OpsContext):
  import ctx.{ common, zfs }

  def props(mode: PropsMode, opts: PropsOptions, output: PropsOutput): IO[Unit] =
    mode match
      case PropsMode.Show => show(opts, output)
      // --dry-runではzfs setを実行せず、ログファイルも作らない
      case PropsMode.Plan                   => compare(opts, output, None)
      case PropsMode.Apply if common.dryRun => compare(opts, output, None)
      case PropsMode.Apply                  =>
        Props.openLog(Props.stateDirOf(opts)).use: (path, log) =>
          output.warn(s"log file: $path") *> compare(opts, output, Some(log))

  private def loadIndex(refresh: Boolean): IO[Index] =
    val reindex = Reindex(ctx)
    if refresh then reindex.reindex else reindex.loadOrCreateIndex

  /** --recursiveなら、S3にバックアップがあるdatasetを親から順に返す。そうでなければ--datasetのみを返す */
  private def datasets(opts: PropsOptions): IO[List[String]] =
    if !opts.recursive then IO.pure(List(common.dataset))
    else
      Tree.remoteDatasets(ctx).flatTap: ds =>
        IO
          .raiseError(Z3SError.Runtime(s"no backups of ${common.dataset} or its descendants on S3"))
          .whenA(ds.isEmpty)

  /** このdatasetの<SNAPSHOT>のバックアップ。--recursiveでバックアップがなければNoneにする */
  private def entryOf(index: Index, snapshot: String, recursive: Boolean): IO[Option[IndexEntry]] =
    val name = s"${common.dataset}@$snapshot"
    index.entries.find(_.header.snapshot == name) match
      case Some(e)           => IO.pure(Some(e))
      case None if recursive => IO.pure(None)
      case None              => IO.raiseError(Z3SError.Runtime(s"$name is not found in the index"))

  // ---- show ----

  private def show(opts: PropsOptions, output: PropsOutput): IO[Unit] =
    for
      dss <- datasets(opts)
      sections <- dss.flatTraverse: ds =>
        val child = Props(ctx.forDataset(ds))
        child.loadIndex(opts.refresh).flatMap(
          child.entryOf(_, opts.snapshot, opts.recursive)
        ).flatMap:
          case Some(e) => IO.pure(List(ds -> e))
          case None    => output
            .warn(s"warning: $ds has no backup @${opts.snapshot}; skipping")
            .as(Nil)
      text =
        if !opts.recursive then
          sections.headOption.fold("")((_, e) =>
            if opts.json then Props.showJson(e) else Props.showTable(e)
          )
        else if opts.json then
          sections
            .map((ds, e) => s"${Json.encode(ds).toUtf8String}:${Props.showJson(e)}")
            .mkString("{", ",", "}")
        else sections.map((ds, e) => s"== $ds\n${Props.showTable(e)}").mkString("\n\n")
      _ <- output.text(text)
    yield ()

  // ---- plan / apply ----

  private def compare(
      opts: PropsOptions,
      output: PropsOutput,
      log: Option[BufferedWriter],
  ): IO[Unit] =
    val root = common.dataset
    val targetRoot = opts.target.getOrElse(root)
    for
      dss <- datasets(opts)
      results <- dss.traverse: ds =>
        val target = targetRoot + ds.stripPrefix(root)
        val run = Props(ctx.forDataset(ds)).compareDataset(target, opts, output, log)
        if !opts.recursive then run.map(Right(_))
        else
          // ある datasetで失敗しても、子のプロパティの設定は親の設定の成否に依存しないため、子孫を続けて処理する
          run.attempt.flatTap:
            case Left(e) => output.warn(s"error: $ds: ${e.getMessage}")
            case _       => IO.unit
      outcome = results.collect { case Right(o) => o }.foldLeft(PropsOutcome.empty)(_ ++ _)
      treeFailures = dss.zip(results).collect { case (ds, Left(e)) => (dataset = ds, error = e) }
      _ <- reportFailedSets(outcome.failedSets, output)
      _ <- Tree.raiseFailures(treeFailures, Nil, dss.size)
      _ <- IO
        .raiseError(Z3SError.Runtime(Props.failureMessage(outcome)))
        .whenA(outcome.failedSets.nonEmpty || outcome.targetErrors > 0)
    yield ()
  end compare

  private def reportFailedSets(failed: List[PropsRow], output: PropsOutput): IO[Unit] = output
    .warn(
      (s"failed to set ${failed.size} property(ies):" :: failed.map(r =>
        s"  ${r.dataset} ${r.property}=${r.recorded.value}: ${r.error.getOrElse("")}"
      )).mkString("\n")
    )
    .whenA(failed.nonEmpty)

  /** 1つのdatasetのバックアップチェーンについて、復元先datasetと復元先スナップショットの記録値を比較し、必要なら設定する */
  private def compareDataset(
      target: String,
      opts: PropsOptions,
      output: PropsOutput,
      log: Option[BufferedWriter],
  ): IO[PropsOutcome] =
    for
      index <- loadIndex(opts.refresh)
      entry <- entryOf(index, opts.snapshot, opts.recursive)
      outcome <- entry match
        case None =>
          output
            .warn(s"warning: ${common.dataset} has no backup @${opts.snapshot}; skipping")
            .as(PropsOutcome.empty)
        case Some(e) =>
          Planner.restoreChain(index, e.header.snapshot).liftTo[IO].flatMap: chain =>
            zfs.datasetExists(target).flatMap:
              case false =>
                output
                  .warn(s"error: target dataset $target does not exist")
                  .as(PropsOutcome(Nil, 1))
              case true =>
                for
                  locals <- zfs.listSnapshots(target).map(_.map(_.shortName).toSet)
                  targets <- Props.targets(chain, target, locals, output.warn)
                  outcomes <- targets.traverse(compareTarget(_, opts, output, log))
                yield outcomes.foldLeft(PropsOutcome.empty)(_ ++ _)
    yield outcome

  private def compareTarget(
      t: PropsTarget,
      opts: PropsOptions,
      output: PropsOutput,
      log: Option[BufferedWriter],
  ): IO[PropsOutcome] =
    def emit(r: PropsRow): IO[Unit] = log.traverse_(Props.writeLog(_, r)) *> output.row(r)

    zfs.allProperties(t.name).attempt.flatMap:
      case Left(e) =>
        output
          .warn(s"error: cannot read the properties of ${t.name}: ${e.getMessage}")
          .as(PropsOutcome(Nil, 1))
      case Right(current) =>
        Props.classify(t, current, opts.isExcluded).traverse: r =>
          // zfs setの途中でプロセスが止まっても変更前の値を読めるよう、setの行を先に出力する
          val set: IO[Option[PropsRow]] =
            (r.action, log) match
              case (PropsAction.Set, Some(_)) =>
                zfs.setProperty(t.name, r.property, r.recorded.value).flatMap:
                  case Right(()) => IO.pure(None)
                  case Left(err) =>
                    val failed = r.copy(
                      action = PropsAction.Failed,
                      error = Some(err),
                    )
                    emit(failed).as(Some(failed))
              case _ => IO.pure(None)
          emit(r) *> set
        .map(failed => PropsOutcome(failed.flatten, 0))
  end compareTarget
end Props


object Props:
  /** 既定の除外対象プロパティ。値が送信元マシンの環境を指すか、設定した時点で効果がdatasetの外に及ぶもの */
  val DefaultExcluded: Set[String] = Set(
    "mountpoint",
    "sharenfs",
    "sharesmb",
    "keylocation",
    "zoned",
    "context",
    "fscontext",
    "defcontext",
    "rootcontext",
    "reservation",
    "refreservation",
    "canmount",
  )

  /** 記録値のある各プロパティを、名前の順に分類する */
  def classify(
      t: PropsTarget,
      current: Map[String, PropertyValue],
      isExcluded: String => Boolean,
  ): List[PropsRow] =
    val backup = BackupRef(t.entry.key, t.entry.header.createdAt)
    t.recorded.toList.sortBy(_._1).map: (property, recorded) =>
      val old = current.get(property)
      val action =
        if isExcluded(property) then PropsAction.Exclude
        else if old.exists(_.value == recorded.value) then PropsAction.Same
        else PropsAction.Set
      PropsRow(action, t.name, property, old, recorded, backup)

  /** 復元先datasetと、バックアップチェーンの各バックアップに対応する復元先スナップショットを返す。
   *  記録値のないバックアップと、存在しない復元先スナップショットは警告して除く
   */
  def targets(
      chain: List[IndexEntry],
      target: String,
      localSnapshots: Set[String],
      warn: String => IO[Unit],
  ): IO[List[PropsTarget]] =
    val last = chain.last
    val datasetTarget = last.header.properties match
      case None =>
        warn(
          s"warning: ${last.key} does not record dataset properties; not setting them on $target"
        ).as(Nil)
      case Some(ps) => IO.pure(List(PropsTarget(target, ps, last)))
    val snapshotTargets = chain.flatTraverse: e =>
      val short = e.header.snapshot.substring(e.header.snapshot.indexOf('@') + 1)
      val name = s"$target@$short"
      if !localSnapshots.contains(short) then
        warn(s"warning: $name does not exist; not setting the properties recorded in ${e.key}")
          .as(Nil)
      else
        e.header.snapshotProperties match
          case None => warn(
            s"warning: ${e.key} does not record snapshot properties; not setting them on $name"
          ).as(Nil)
          case Some(ps) => IO.pure(List(PropsTarget(name, ps, e)))
    (datasetTarget, snapshotTargets).mapN(_ ++ _).map(_.filter(_.recorded.nonEmpty))
  end targets

  def failureMessage(o: PropsOutcome): String = List(
    Option.when(o.failedSets.nonEmpty)(s"failed to set ${o.failedSets.size} property(ies)"),
    Option.when(o.targetErrors > 0)(s"could not compare ${o.targetErrors} target(s)"),
  ).flatten.mkString("; ")

  // ---- show ----

  private def tableOf(ps: Option[Map[String, PropertyValue]]): String =
    ps match
      case None                 => "  (not recorded)"
      case Some(m) if m.isEmpty => "  (none)"
      case Some(m)              =>
        val rows = List("PROPERTY", "VALUE", "SOURCE") :: m.toList.sortBy(_._1).map((k, v) =>
          List(k, v.value, v.source)
        )
        val widths = rows.head.indices.map(i => rows.map(_(i).length).max)
        rows
          .map(r =>
            "  " + r.zip(widths).map((s, w) => s.padTo(w, ' ')).mkString("  ").stripTrailing
          )
          .mkString("\n")

  def showTable(e: IndexEntry): String =
    val h = e.header
    val version = h.zfsVersion.fold("(not recorded)")(v =>
      (v.userland :: v.kernel.toList).mkString(", ")
    )
    s"""backup: ${e.key} (created ${h.createdAt})
       |zfsVersion: $version
       |properties:
       |${tableOf(h.properties)}
       |snapshotProperties:
       |${tableOf(h.snapshotProperties)}""".stripMargin

  /** ヘッダのzfsVersion、propertiesとsnapshotPropertiesを出力する。ヘッダにないキーはnullにする */
  def showJson(e: IndexEntry): String =
    val h = e.header
    given io.bullet.borer.Encoder[IndexEntry] =
      io.bullet.borer.Encoder: (w, _) =>
        def props(ps: Option[Map[String, PropertyValue]]): Unit =
          ps match
            case None    => w.writeNull()
            case Some(m) =>
              w.writeMapStart()
              m.toList.sortBy(_._1).foreach: (k, v) =>
                w.writeString(k).writeMapStart()
                w.writeString("value").writeString(v.value)
                w.writeString("source").writeString(v.source)
                w.writeBreak()
              w.writeBreak()
        w.writeMapStart()
        w.writeString("zfsVersion")
        h.zfsVersion match
          case None    => w.writeNull()
          case Some(v) =>
            w.writeMapStart()
            w.writeString("userland").writeString(v.userland)
            v.kernel.foreach(k => w.writeString("kernel").writeString(k))
            w.writeBreak()
        w.writeString("properties")
        props(h.properties)
        w.writeString("snapshotProperties")
        props(h.snapshotProperties)
        w.writeBreak()
    Json.encode(e).toUtf8String
  end showJson

  // ---- log file ----

  /** 状態ディレクトリは、backupと同じく--state-dir、Z3S_STATE_DIR、XDG_STATE_HOMEの順に決める。CLIがこの順で値を入れる */
  def stateDirOf(opts: PropsOptions): Path = opts.stateDir.getOrElse(
    sys.env
      .get("XDG_STATE_HOME")
      .filter(_.nonEmpty)
      .map(Path.of(_))
      .getOrElse(Path.of(sys.props("user.home"), ".local", "state"))
      .resolve("z3s")
  )

  private val TimeFormat =
    DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

  /** 大文字と小文字を区別しないファイルシステムでも識別子が異なればパスが異なるよう、英小文字と数字のみを使う */
  private val IdChars = "abcdefghijklmnopqrstuvwxyz0123456789"

  def logFileName(start: Instant, id: String): String = s"${TimeFormat.format(start)}-$id.jsonl"

  private def randomId: IO[String] =
    IO:
      val r = ThreadLocalRandom.current()
      String.valueOf(Array.fill(5)(IdChars.charAt(r.nextInt(IdChars.length))))

  /** `<state-dir>/props-apply/`にログファイルを排他的に作る。同じパスのファイルがあれば識別子を作り直す */
  def openLog(stateDir: Path): Resource[IO, (Path, BufferedWriter)] =
    val dir = stateDir.resolve("props-apply")
    def create(start: Instant): IO[(Path, BufferedWriter)] =
      randomId.flatMap: id =>
        val path = dir.resolve(logFileName(start, id))
        IO.blocking(
          path -> Files.newBufferedWriter(
            path,
            UTF_8,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
          )
        ).recoverWith:
          case _: FileAlreadyExistsException => create(start)
    Resource.make(
      IO.blocking(Files.createDirectories(dir)) *> IO.realTimeInstant.flatMap(create)
    )((_, w) => IO.blocking(w.close()))

  /** 1行ごとにflushし、プロセスが止まっても出力済みの行をファイルに残す */
  def writeLog(w: BufferedWriter, r: PropsRow): IO[Unit] =
    IO.blocking:
      w.write(r.json)
      w.write("\n")
      w.flush()
end Props
