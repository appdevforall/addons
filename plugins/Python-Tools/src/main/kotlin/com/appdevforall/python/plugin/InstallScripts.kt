package com.appdevforall.python.plugin

/** The apt install scripts, free of Android types so unit tests can read them. */
internal object InstallScripts {
    // Succeeds while an apt or dpkg process runs. Found by name in /proc since pgrep may be missing.
    internal const val APT_BUSY_CHECK = "cat /proc/[0-9]*/comm 2>/dev/null | grep -qxE 'apt|apt-get|dpkg'"
    internal const val APT_OPTS =
        "-q -y -o DPkg::Lock::Timeout=120 -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold"

    // POSIX sh. The two repair steps never stop the chain; -f install has --no-remove so that mending
    // broken dependencies never removes the student's other packages (it stops instead, and the
    // install step reports); update and install decide the outcome.
    // A stopped install kills only its shell, so first wait (up to 60 x 5 s) for any apt or dpkg
    // it left running, found by name in /proc since pgrep may be missing; then the lock retries report.
    // dpkg has no lock timeout, so a held lock is retried (12 x 10 s) and then fails as a lock error.
    // stdin is the IDE's pipe, which never closes, so a config-file prompt would wait forever: read
    // from /dev/null, and have dpkg keep the existing config files, as APT_OPTS does for apt-get.
    // The dpkg repair output goes to stderr, so a failure there reaches the failure text with apt's own.
    internal const val INSTALL_SCRIPT_BASE =
        "export DEBIAN_FRONTEND=noninteractive\n" +
            "export LC_ALL=C\n" +
            "exec </dev/null 1>&2\n" +
            "w=0\n" +
            "while $APT_BUSY_CHECK; do\n" +
            "  w=\$((w+1))\n" +
            "  if [ \"\$w\" -gt 60 ]; then break; fi\n" +
            "  sleep 5\n" +
            "done\n" +
            "echo '${InstallDiagnostics.STEP_REPAIR}'\n" +
            "n=0\n" +
            "while :; do\n" +
            "  out=\$(dpkg --force-confdef --force-confold --configure -a 2>&1) && break\n" +
            "  case \"\$out\" in\n" +
            "    *\"locked by another process\"*|*\"Could not get lock\"*)\n" +
            "      n=\$((n+1))\n" +
            "      if [ \"\$n\" -ge 12 ]; then printf '%s\\n' \"\$out\" >&2; exit 1; fi\n" +
            "      sleep 10;;\n" +
            "    *) break;;\n" +
            "  esac\n" +
            "done\n" +
            "printf '%s\\n' \"\$out\" >&2\n"

    internal const val REPAIR_FLAGS = "$APT_OPTS --no-remove -f install"
    internal const val INSTALL_SCRIPT_PREAMBLE = INSTALL_SCRIPT_BASE + "apt-get $REPAIR_FLAGS || true\n"

    // The pip-only repair. The -f repair can upgrade Python too (--no-remove blocks only removals), and
    // it runs before the install plan guard, so it is simulated first with the same flags (-s) and, if
    // the plan touches python, nothing runs: PYTHON_CHANGE_MARKER and exit 3, as the install guard does.
    // It runs after apt-get update, so the decision uses fresh package lists, not a stale cache.
    // The marker alone classifies it (see InstallDiagnostics), whichever step tag came last. The plan is
    // printed to stderr for the log. If the simulation itself fails, the repair is skipped rather than
    // run unchecked; the install step then fails or succeeds on its own.
    internal val PIP_REPAIR_GUARD =
        "rplan=\$(apt-get -s $REPAIR_FLAGS 2>&1); rst=\$?\n" +
        "if [ \"\$rst\" -ne 0 ]; then printf '%s\\n' \"\$rplan\" >&2\n" +
        "elif printf '%s\\n' \"\$rplan\" | grep -qE '${InstallDiagnostics.PYTHON_PLAN_PATTERN}'; then\n" +
        "  printf '%s\\n' \"\$rplan\" >&2; echo '${InstallDiagnostics.PYTHON_CHANGE_MARKER}'; exit 3\n" +
        "else\n" +
        "apt-get $REPAIR_FLAGS || true\n" +
        "fi\n"

    // stdout goes to stderr (exec 1>&2 above) and each step prints a marker as it starts, so the
    // failure text can tell the repair, update and install steps apart (see InstallDiagnostics).
    internal fun marker(step: String) = "echo '$step'\n"

    /** Succeeds when the interpreter starts. Unlike `--version`, it also needs libpython and the standard library. */
    internal const val PYTHON_CHECK = "python -c ''"
    internal const val PIP_CHECK = "python -m pip --version"

    // pip only. A working Python must not change: a new minor version drops the student's
    // site-packages, and --no-upgrade stops only the named package, not a dependency. So the install
    // is simulated first (-s), and is not run if the plan installs, upgrades or removes python,
    // python3* or libpython*; it then exits 3 with PYTHON_CHANGE_MARKER on stderr. When dpkg already
    // lists python-pip as installed, a plain install does nothing for damaged files, so it is reinstalled.
    // The real install uses exactly the plan's flags (PIP_INSTALL_FLAGS) minus -s, so it cannot do what the
    // plan did not show. It has no --no-upgrade: with --reinstall that makes apt print "Skipping python-pip,
    // it is already installed and upgrade is not set" and do nothing; without --reinstall python-pip is not
    // installed, so --no-upgrade would change nothing. The plan check above is what guards Python.
    internal const val PIP_FLAGS = "--no-install-recommends"
    internal const val PIP_INSTALL_ARGS = "$PIP_FLAGS \$pipflag install python-pip"
    internal const val PIP_PLAN = "apt-get -s $PIP_INSTALL_ARGS 2>&1"
    internal const val PIP_FLAG_SETUP =
        "pipflag=\n" +
            "if dpkg -s python-pip 2>/dev/null | grep -q '^Status: install ok installed'; then pipflag=--reinstall; fi\n"
    // With no package lists and no network, apt-get -s (and the real install) say "Reinstallation of
    // python-pip is not possible, it cannot be downloaded." and exit 0 having done nothing. That is a
    // failure, not a success: print the line to stderr and exit 1 inside the install step.
    internal const val CANNOT_DOWNLOAD_GREP = "grep '${InstallDiagnostics.CANNOT_DOWNLOAD}'"
    internal const val CANNOT_DOWNLOAD_CHECK_PLAN =
        "if printf '%s\\n' \"\$plan\" | $CANNOT_DOWNLOAD_GREP >&2; then exit 1; fi\n"
    internal const val CANNOT_DOWNLOAD_CHECK_OUT =
        "if printf '%s\\n' \"\$out\" | $CANNOT_DOWNLOAD_GREP >&2; then exit 1; fi\n"
    // A reinstall that apt skipped leaves pip broken: fail on stderr, never exit 0. An upgrade of
    // python-pip instead of a reinstall is fine, so only apt's skip line counts.
    internal const val NOT_REINSTALLED_CHECK =
        "if printf '%s\\n' \"\$out\" | grep -q '${InstallDiagnostics.UPGRADE_NOT_SET}'; then\n" +
            "  echo 'E: ${InstallDiagnostics.NOT_REINSTALLED}' >&2; exit 1\n" +
            "fi\n"
    // After dpkg is configured (INSTALL_SCRIPT_BASE): the lists are refreshed, then the guarded repair
    // runs under its own step tag, then pip is planned and installed.
    internal val PIP_STEPS =
        marker(InstallDiagnostics.STEP_UPDATE) +
        "apt-get $APT_OPTS update\n" +
        marker(InstallDiagnostics.STEP_REPAIR) +
        PIP_REPAIR_GUARD + PIP_FLAG_SETUP +
        marker(InstallDiagnostics.STEP_INSTALL) +
        "plan=\$($PIP_PLAN) || { printf '%s\\n' \"\$plan\" >&2; exit 1; }\n" +
        CANNOT_DOWNLOAD_CHECK_PLAN +
        "if printf '%s\\n' \"\$plan\" | grep -qE '${InstallDiagnostics.PYTHON_PLAN_PATTERN}'; then\n" +
        "  echo '${InstallDiagnostics.PYTHON_CHANGE_MARKER}'; exit 3\n" +
        "fi\n" +
        "out=\$(apt-get $APT_OPTS $PIP_INSTALL_ARGS 2>&1) || " +
        "{ printf '%s\\n' \"\$out\" >&2; exit 1; }\n" +
        "printf '%s\\n' \"\$out\" >&2\n" +
        CANNOT_DOWNLOAD_CHECK_OUT +
        NOT_REINSTALLED_CHECK +
        "apt-get clean || true\n"
    internal val PIP_INSTALL_SCRIPT = INSTALL_SCRIPT_BASE + PIP_STEPS

    // Runs after the repair steps of the Python install, which may have been enough (an interrupted
    // install that dpkg could finish). If pip works too, nothing is left to do, so it ends here, which also
    // works offline. If only pip is left, Python works, so it must not change: the guarded pip steps run.
    internal val STOP_IF_PYTHON_WORKS =
        "if $PYTHON_CHECK >/dev/null 2>&1; then\n" +
            "if $PIP_CHECK >/dev/null 2>&1; then exit 0; fi\n" +
            PIP_STEPS +
            "exit 0\n" +
            "fi\n"

    // A Python that dpkg lists as installed but that does not work has damaged files: a plain install would
    // do nothing and exit 0, so it is reinstalled. apt downloads before it unpacks, so offline nothing changes.
    internal const val REINSTALL_FLAG_SETUP =
        "reflag=\n" +
            "if dpkg -s python 2>/dev/null | grep -q '^Status: install ok installed'; then reflag=--reinstall; fi\n"

    // update has no Error-Mode=any: that failed the whole install when one source, such as a mirror
    // that is down or a repo the student added, gave a warning. A real outage still fails the install
    // step, and the message then comes from apt's own error line.
    internal val PYTHON_INSTALL_SCRIPT = INSTALL_SCRIPT_PREAMBLE + STOP_IF_PYTHON_WORKS + REINSTALL_FLAG_SETUP +
        marker(InstallDiagnostics.STEP_UPDATE) +
        "apt-get $APT_OPTS update\n" +
        marker(InstallDiagnostics.STEP_INSTALL) +
        "out=\$(apt-get $APT_OPTS \$reflag install python python-pip 2>&1) || " +
        "{ printf '%s\\n' \"\$out\" >&2; exit 1; }\n" +
        "printf '%s\\n' \"\$out\" >&2\n" +
        CANNOT_DOWNLOAD_CHECK_OUT +
        "apt-get clean || true\n"
}
