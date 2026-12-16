# Setting up your PC for Copperbrew

You don't need to write code. Claude Code does the work; this page gets it started.

## 1. Install Claude Code

Follow Anthropic's install guide: https://docs.claude.com/en/docs/claude-code/overview. Sign in with
the same Claude account you use in the app.

## 2. Make the project folder

Make a folder called `project` anywhere you like, and inside it a folder called `jars`. Copy your
mod jars into `jars`. Claude never changes, moves or deletes anything in `jars`.

```
project/
  jars/          your mod jars
```

## 3. Start Claude Code in the project folder

Open a terminal in `project` (on Windows: in File Explorer, open the folder, type `cmd` in the
address bar and press Enter; on Linux or Mac: right-click the folder and open a terminal there) and
run:

```
claude
```

Then paste this:

> Clone the GitHub repository AsinineO/Copperbrew into a folder called `copperbrew` here, next to
> `jars`, then read its CLAUDE.md and docs/SETUP.md and do the "Next steps" in CLAUDE.md. Ask me
> before installing anything.

The repository is private, so Claude Code will ask you to sign in to GitHub the first time. It may
suggest installing the GitHub command-line tool (`gh`) and running `gh auth login`; follow its
prompts in the browser window that opens.

## 4. What Claude Code will install (with your permission)

- **Git**, to fetch and save the code.
- **Rust**, through `rustup`. Ristretto needs Rust 1.100.1; `rustup` picks it up automatically from
  Ristretto's own settings. On Windows, Rust also needs Microsoft's C++ build tools: the `rustup`
  installer offers to install them (choose "Desktop development with C++"). On Linux, a C compiler
  (`build-essential` on Debian or Ubuntu) does the same job.
- **Java 25** (a JDK), for compiling the test programs and as the reference Minecraft uses. Your
  Minecraft launcher already has a Java 25 runtime; Claude Code can use that one for running.
- **Python 3**, for the benchmark runner.

It will also make two more folders next to `jars`: `upstream` (copies of hfc, Horizon, Pumpkin and
Ristretto, for reference and patching) and `cache` (test caches). Nothing from `jars`, `upstream`
or `cache` is ever uploaded.

## 5. Your machine

32 GB of memory is plenty. Keep about 40 GB of disk free: Ristretto's build output alone takes
about 5 GB, Copperbrew's runtime about 1 GB more, and Horizon's several times that. Building Horizon (125 Rust crates) takes a while the first time, from
several minutes to half an hour depending on the processor; later builds are much faster.
