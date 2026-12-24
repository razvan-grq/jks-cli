<p align="center">
  <img alt="jnks — hooded, red-eyed terminal butler logo" src="docs/assets/jnks-logo.png" width="160">
</p>

# jnks

Jenkins from your terminal. Check your builds, wait for them to finish, read the logs and save the results without opening the browser. If you know `gh` or `glab`, you'll feel at home.

- **Nothing else to install.** It is one file that starts in about 10 ms, for macOS, Linux and Windows. You don't need Java.
- **Safe to hand to an AI agent.** The default version only reads: it has no command that starts a build.
- **Made for scripts too.** Every result has an exit code you can rely on, `--json` output, and logs byte for byte as Jenkins stored them.

## Install

**macOS and Linux**

```sh
curl -fsSL https://raw.githubusercontent.com/razvan-grq/jnks-cli/main/scripts/install.sh | sh
```

**Windows PowerShell** (no administrator rights needed)

```powershell
irm https://raw.githubusercontent.com/razvan-grq/jnks-cli/main/scripts/install.ps1 | iex
```

The installer checks the download against its published checksum. If your system blocks the program, see [platform notes](docs/setup-and-notes.md#platform-notes).

Used it when it was still called `jks`? See [upgrading from jks](docs/setup-and-notes.md#upgrading-from-jks).

## First steps

```sh
jnks init          # connects to your Jenkins and adds your first job
jnks status        # what is running and what failed recently
jnks run list      # builds of the branch you are on
```

`jnks init` asks for the address of your Jenkins, an API token and the link of one job. After that, `jnks` works out the job and branch from the Git folder you are in.

## Everyday use

```sh
jnks run view service-a#14                      # result, stages, tests
jnks run log service-a#14 --tail 200            # the end of the log
jnks run watch --timeout 20m --notify           # wait for your builds, then show a desktop alert
jnks run save service-a#14 ./build-14           # keep everything for later, offline

jnks status -j service-a --all --watch          # live view of one job, whoever started the builds
jnks run watch -j service-a -b PR-42 --follow --notify   # an alert for every new build of a merge request
```

`service-a` is the short name you gave a job, and `#14` is the build number. A branch goes in between: `service-a:feature/login#14`.

### Paste a link from Jenkins

Wherever `jnks` asks for a build or a job, you can paste the address from your browser. Put it in quotes, because some links contain characters your shell would act on.

```sh
jnks run view 'https://jenkins.example.com/job/Platform/job/service-a/job/main/14/console'
jnks status -j 'https://jenkins.example.com/job/Platform/job/service-a/'
```

To go the other way and get a link you can share:

```sh
jnks run url service-a:main#14
```

`jnks` only follows links to the Jenkins of the profile you are using. If a link belongs to another profile, it tells you which one.

### Shell completion

```sh
eval "$(jnks completion zsh)"    # or: bash
jnks completion fish | source
```

```powershell
jnks completion powershell | Out-String | Invoke-Expression
```

## Two versions

| Version | What it can do | Install |
|---|---|---|
| **Read-only** (default) | Everything on this page | the commands above |
| **Full** | Also starts builds (`run start`) and reads a limited set of Jenkins API addresses (`api`) | add `--all` |

```sh
curl -fsSL https://raw.githubusercontent.com/razvan-grq/jnks-cli/main/scripts/install.sh | sh -s -- --all
```

```powershell
& ([scriptblock]::Create((irm https://raw.githubusercontent.com/razvan-grq/jnks-cli/main/scripts/install.ps1))) -All
```

In the full version you decide which jobs may be started and which branches and parameters are protected. `--dry-run` shows what would be started without starting it.

## Using it with an AI agent

Agents don't discover `jnks` by themselves. Save the built-in instructions into your agent's skills folder:

```sh
jnks skill -o <agent-skills-folder>/jnks-jenkins-cli/SKILL.md
```

Also give the agent a Jenkins account that can only read. [How to set that up](docs/setup-and-notes.md#using-jnks-with-an-ai-agent).

## More

- [Setup and notes](docs/setup-and-notes.md): notifications, agent accounts, protected branches, platform notes, building from source
- [Roadmap](ROADMAP.md): what was released and what comes next
- [SKILL.md](SKILL.md): the instructions for agents, with every command and exit code
- [Specification](spec/INDEX.md) and [contributor guide](AGENTS.md)

## License

[MIT](LICENSE)
