package dev.capslock.z3s

class CliSuite extends UnitSpec:
  private def restoreForce(args: String*): Option[Boolean] =
    Cli.command.parse(
      List("restore", "daily-1", "--bucket", "b", "--dataset", "tank/data") ++ args,
      Map.empty,
    ) match
      case Right((_, _, Cmd.Restore(_, _, force, _, _))) => Some(force)
      case _                                             => None

  test("restore accepts -F as a synonym of --force"):
    restoreForce() should ===(Some(false))
    restoreForce("--force") should ===(Some(true))
    restoreForce("-F") should ===(Some(true))

  private def props(args: String*): Either[com.monovore.decline.Help, Cmd] = Cli.command
    .parse(List("props") ++ args ++ List("--bucket", "b", "--dataset", "tank/data"), Map.empty)
    .map(_._3)

  test("props subcommands are parsed"):
    props("show", "daily-1", "--json") should ===(
      Right(
        Cmd.Props(
          ops.PropsMode.Show,
          ops.PropsOptions(
            "daily-1",
            json = true,
          ),
        )
      )
    )
    inside(props("apply", "daily-1", "--include", "mountpoint", "--state-dir", "/s")):
      case Right(Cmd.Props(ops.PropsMode.Apply, o)) =>
        o.include should ===(Set("mountpoint"))
        o.stateDir should ===(Some(java.nio.file.Path.of("/s")))
    inside(props("plan", "daily-1", "-r", "--target", "pool/r")):
      case Right(Cmd.Props(ops.PropsMode.Plan, o)) =>
        o.recursive should ===(true)
        o.target should ===(Some("pool/r"))
        o.stateDir should ===(None)

  test("a property in both --include and --exclude is a usage error"):
    inside(props("plan", "daily-1", "--include", "atime", "--exclude", "atime")):
      case Left(help) => help.errors.mkString should include(
        "--include and --exclude both name: atime"
      )
end CliSuite
