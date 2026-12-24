# Setup and notes

The details behind the [README](../README.md).

- [Links from Jenkins](#links-from-jenkins)
- [Desktop notifications](#desktop-notifications)
- [Using jnks with an AI agent](#using-jnks-with-an-ai-agent)
- [Protecting branches in the full version](#protecting-branches-in-the-full-version)
- [Platform notes](#platform-notes)
- [Upgrading from jks](#upgrading-from-jks)
- [Building from source](#building-from-source)
- [Making a release](#making-a-release)

## Links from Jenkins

You can paste a link instead of a build (`service-a#14`) or a job (`service-a`). Any page of the build works, such as its console, an artifact or a test report, and so do links that go through a Jenkins view.

A few things to know:

- **Quote the link.** Characters such as `&`, `?`, `(` and `%` mean something to most shells.
- **The link must match your profile.** `jnks` compares the scheme, host, port and path with the address in the profile you are using, and it does so before it contacts anything. If the link belongs to another profile, add `-P <profile>`. `jnks` never switches by itself.
- **Links to "last build" are refused.** Jenkins links such as `lastBuild` or `lastSuccessfulBuild` point to a different build over time. Use the build number instead.
- **A link names the whole page, not just a job.** `jnks run list -j <link>` shows the builds of that page, even if your Git folder is on another branch, and `jnks run start <link>` starts exactly that job.

`jnks run url <build>` prints the link of a build. It works without contacting Jenkins, so it does not check that the build still exists.

## Desktop notifications

Add `--notify` to `jnks run watch` to get a desktop alert when a build finishes. Use `--notify=failure` to hear only about failed and unstable builds.

- **Alerts last as long as the command.** When `run watch` ends, so do the alerts. Nothing keeps running in the background.
- **Following a job or merge request:** `jnks run watch -j <job> -b <branch> --follow --notify` alerts you about every new build until you stop it. Without `--follow` it watches only the latest one.
- **What an alert shows:** the short name of the job, the build number, the result and the duration, for example `Build #14 on project service-a passed (3m 12s)`. It leaves out branch names, titles, parameters and logs, because alerts can appear on a locked screen.
- **If alerts don't work,** `jnks` warns once and carries on. The result and the exit code stay the same.

What each system needs:

| System | Needs | Good to know |
|---|---|---|
| macOS | Nothing extra | Allow notifications for Script Editor or your terminal. The alert always has Script Editor's icon. |
| Linux | `notify-send` (package `libnotify-bin`) or `gdbus`, and a desktop session | |
| Windows | Nothing extra | Focus Assist and your notification settings apply. |

## Using jnks with an AI agent

Save the built-in instructions into your agent's skills folder, and run this again after each update of `jnks`:

```sh
jnks skill -o <agent-skills-folder>/jnks-jenkins-cli/SKILL.md
```

The read-only version has no command that starts a build, and no option adds one. That protects you from mistakes, but it is not a security boundary: the agent could still use your API token in some other way. So give it a Jenkins account that can only read, and Jenkins itself will refuse everything else.

With the Role-based Authorization Strategy plugin, that account needs:

- **Global role:** `Overall/Read`. Leave out `Overall/SystemRead`, `Overall/Administer` and everything under `Credentials`.
- **Item role**, limited to your team's folders: `Job/Read`, and `View/Read` if you like. Leave out `Job/Build`, `Job/Cancel`, `Job/Configure`, `Job/Workspace`, `Job/ExtendedRead` and `Run/Replay`.

## Protecting branches in the full version

`protected_branches` looks at the branch of the job you start. It does not look at parameters. If a job takes its branch as a parameter, `jnks run start -p BRANCH=main` still goes through, even when `main` is protected.

Protect that parameter too, and list the values that are fine to build:

```yaml
protected_branches: [main]
protected_params:
  BRANCH:                          # the parameter name your job uses
    safe_values: [develop, staging]
```

Any other value is now refused with exit code `13`, including the job's own default, unless you add `--allow-protected`. Values must match exactly; wildcards don't work here.

## Platform notes

- **macOS says the file can't be opened:** this happens when you download it with a browser. Run `xattr -d com.apple.quarantine ~/.local/bin/jnks` once.
- **Windows reports a missing DLL:** install the Microsoft Visual C++ Redistributable (`vc_redist.x64.exe`). Most developer machines already have it.
- **Checking where a download came from:** releases built by GitHub carry a signed record of their origin. The release notes say so when a file was built elsewhere.
  ```sh
  gh attestation verify jnks-vX.Y.Z-macos-arm64.tar.gz --repo razvan-grq/jnks-cli
  ```

## Upgrading from jks

Version 0.7.0 renamed the command from `jks` to `jnks`, because `jks` is also the name of a Java file format. Your settings are not moved for you, since that folder holds credentials.

1. Install `jnks`, then rename the settings folder: `mv ~/.config/jks ~/.config/jnks` (PowerShell: `Rename-Item "$HOME\.config\jks" jnks`). Until you do, `jnks` reminds you.
2. If a profile uses `credential_store: keychain` on macOS or Linux, run `jnks auth login -P <profile>` again. The stored entry has a new name.
3. Rename `JKS_CONFIG_DIR`, `JKS_PROFILE` and `JKS_CREDENTIALS` to `JNKS_...` in your shell profile and scripts, and set up shell completion again.
4. Replace the agent instructions: delete the `jks-jenkins-cli` folder and run `jnks skill -o <agent-skills-folder>/jnks-jenkins-cli/SKILL.md`.
5. Delete the old command and its folder: `~/.local/bin/jks` and `~/.local/share/jks`, or `%LOCALAPPDATA%\Programs\jks`.

Builds you saved earlier still work.

## Building from source

You need GraalVM CE 25.

```sh
./gradlew check                    # tests and static analysis
./gradlew :cli:nativeCompile       # read-only version; add -PjnksEdition=all for the full one
.github/scripts/verify-native.sh cli/build/native/nativeCompile/jnks
```

The [contributor guide](../AGENTS.md) explains the modules and the rules for changes.

On macOS, Gradle can break the GraalVM it downloads by leaving `bin/native-image` empty (`gradle/gradle#28583`). Install GraalVM yourself, for example with SDKMAN or Homebrew, or repair it once with `ln -sf ../lib/svm/bin/native-image <graalvm-home>/bin/native-image`.

## Making a release

First give the version a row in the [roadmap](../ROADMAP.md) if it is a new `X.Y`. Push it to `main`, then run:

```sh
scripts/release.py 0.8.0           # read-only version
scripts/release.py 0.8.0 --all     # the full version as well
```

The script takes `main` as it is on GitHub and works in a temporary copy, so your own checkout stays as it is. It updates the version everywhere it appears, runs the checks and shows you what it is about to push. After you confirm, it commits, creates the tags and pushes everything together. GitHub then builds and publishes the release.

Add `--dry-run` to try it without committing or pushing anything. To add the full version to a release that is already out, run the same command with `--all`.

Don't create tags by hand. The release build refuses a tag that doesn't match the version in the repository.
