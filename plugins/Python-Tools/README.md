# Python Tools

A Python + Flask plugin for Code on the Go

This plugin shows how to add languages and projects to Code on the Go. It contains a version of Python and Flask.

## What it adds

Two Python project templates:

- **Python Flask App** — a Flask web app with routes, HTML templates, static files, error handling, and a sample test.
- **Python Starter** — a minimal Python project with a single entry point and a sample test.

It also installs Python on-device the first time it is needed, and provides built-in run, install-dependencies, and test actions for Python projects.

`.py` files get syntax highlighting from a bundled tree-sitter Python grammar, and code completion, diagnostics (pyflakes), and formatting (yapf) from `pylsp`, which runs on the device. Both are contributed through the plugin API's `LanguageExtension`, and Run app and Run current file use its Terminal service, so the plugin needs Code on the Go 26.51 or later.

## Offline bundle

Python isn't in Code on the Go's release bootstrap. On first launch the plugin installs `python` and `python-pip` with apt from packages.appdevforall.org (about 100 MB to download, so it needs an internet connection once; about 750 MB of free space while it installs, about 650 MB of it kept afterwards, most of it the `clang` toolchain that `python-pip` depends on). If only pip is missing, the plugin installs just `python-pip`, reinstalling it when dpkg already lists it. It first simulates the install, and if that would install, upgrade or remove `python` or `python3*` it does nothing and says so once per launch, because a new Python version drops your installed packages. That case needs the student or a teacher to act: update Python from the Terminal. It also covers `libpython*`. If Python is installed but its files are damaged, the plugin reinstalls it; offline, nothing changes and the message says it needs internet. If the check for Python gets no answer (for example it times out), the plugin installs nothing and says so. The install repairs broken packages without removing any, and a source that fails to update (a mirror that is down, or a repository you added) does not stop it. A failure message names apt's own error. The bundled packages below are installed only after Python works; if you repair Python yourself, they are installed the next time the toolbar of an open Python project refreshes. The plugin bundles what used to need a network connection after that:

- **Wheelhouse** - python-lsp-server with pyflakes and yapf, Flask, gunicorn, and everything they depend on. On first use the plugin installs them with `pip install --no-index` from the bundled files. `ujson` and `markupsafe` have no Android wheels, so they ship as source and are compiled on the device by the `clang` that `python-pip` brings (with `setuptools`, `setuptools-scm`, and `wheel` bundled for the build).
- **Project requirements** are installed automatically when a Python project opens, looking in the wheelhouse first, so the Flask template (Flask and gunicorn) needs no network. Other packages in a project's `requirements.txt` still download from PyPI.
- **Run tests recovery**: when pytest can't load a test file (exit 2) or `conftest.py` (exit 4) because a module is missing, the plugin gives a specific message only in two clear cases, found by walking the dotted name from the project folder through regular packages (`app.models` is `app/models.py`): the whole path exists (so the file isn't missing), or a submodule of a package in the project folder is missing and nothing else in the project shares the top name. Otherwise, when a `.py` file, or a folder Python could import (a package, or a folder holding `.py` files or packages), anywhere in the project has the module's top-level name (a module under `src/`, which a pytest `pythonpath` setting can expose; a helper in another test folder; a namespace folder), it asks you to check the module's name and folder and installs nothing, without naming a path, since which match is meant can't be told. Python matches names exactly, though Android's shared storage finds `Utils.py` when only `utils.py` exists, so a name the project folder has only in another case, in a `.py` file or a folder Python could import, gets a message naming that file or folder and asking you to match the case (`utils.py` for `import Utils`). pytest names the first part of an import Python couldn't find, so this is for a name without a dot, and it needs a capital letter in that name or one of the templates' names: packages and students' modules both have lowercase names, so `import pandas` next to your `Pandas.py` keeps the usual message, which names `requirements.txt`. A match deeper in the project isn't named, since it may not be importable. The message comes at once for a submodule of a package in the project folder (`shop.Cart` with `shop/cart.py`), for the templates' names (`Main.py` for `import main`) and when there is no `requirements.txt`; otherwise `requirements.txt` is installed first, since a package can have that name too (pycryptodome's `Crypto`, with your own `crypto.py`), and the message replaces the usual one if the module is still missing, or follows the failure message if the install fails, since renaming needs no network. A dotted name isn't matched to a `.py` file, which can't hold a submodule. A missing `main`, `app` or `config`, which the templates import (the Flask `app.py` loads `config`), means the file was renamed or moved: it asks you to check the file name and installs nothing. With no such match and no `requirements.txt`, it asks you to check the module's name or `requirements.txt`, without saying to add it, since a module you renamed looks the same and a line for it would fetch an unrelated package. It installs `requirements.txt` when no `.py` file or folder Python could import anywhere in the project (a data folder such as `data/pandas/` doesn't stop it; not counting what is inside virtual environments and build output, though such a folder counts when it has the name and holds `__init__.py`) has the module's top-level name exactly, and also when the search couldn't cover the whole project (over 5000 entries, a folder it can't read, one more than 12 levels deep, or a linked folder), since installing doesn't harm the student's own module. pip runs once per module and `requirements.txt` content: again after the file's content changes, or if a module the check found after the install has gone from the environment, but not for one pip didn't provide or the check couldn't confirm (a dotted name, or a check that ran out of time), until `requirements.txt` changes or Code on the Go restarts. It reports why if that fails (no internet only when pip's retries ran out and it found no version except the bundled ones, or its error is a network one, a requirement pip can't find, or pip's error line), and checks the top-level package with `importlib.util.find_spec`; if it is still missing, it asks you to check the module's name or `requirements.txt`. A dotted name isn't confirmed by that check, so the next test run decides. Recovery runs in the project the test run started in. The decision logic is `TestRecovery` and `TestImportRecovery` (probe, install, notify, launch and clock are injected); unit tests are in `src/test`, run with `testDebugUnitTest`.

`python-bundle.lock` pins every file by URL and SHA-256. `downloadPythonBundle` fetches them at build time (resuming interrupted transfers) and refuses any file whose checksum does not match. To update, regenerate the lock from a `pip install --dry-run --report` run on a device.

## In-app help

Long-pressing a Python command in the editor toolbar shows its documentation, shipped with the
plugin and written into the IDE's `documentation.db` at install time. The plugin binds the
long-press on its own toolbar buttons, so no host change is needed:

- **Tier 1** - one-line summary of what the command runs.
- **Tier 2** - "See more" detail: entry-point order, dependency auto-install, timeouts.
- **Tier 3** - `src/main/assets/docs/index.html`, served offline in the IDE's help viewer.

Tooltip tags are `<plugin.id>.<action id>` (for example
`com.appdevforall.python.plugin.python.run.app`) under the category
`plugin_com.appdevforall.python.plugin`, which is what the IDE derives when it resolves a tooltip
for a plugin-contributed action.

## Disclaimer

Only light testing has been done; use at your own risk. Customer support cannot provide help with this plugin.

