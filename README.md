# Scripted Cloud Plugin

Scripted Cloud provisions Jenkins agents on demand. You supply one command to
create an instance and start an agent, and another to destroy the instance.

Use it if your infrastructure has no Jenkins cloud plugin or the available
plugin lacks a feature you need. For example, you can use a hypervisor's
command-line client, an in-house VM service, a container runtime, or a
Terraform module.

## How it works

You define a cloud with one or more agent templates. A template has labels, a
provision command, and a destroy command.

1. A build enters the queue with a label expression that matches a template.
2. Jenkins creates a node for each new agent. The node name combines the
   template name with a random suffix, for example `linux-x7k2q`.
3. Jenkins runs the provision command on the controller, passing the agent
   name, agent secret, and Jenkins URL as environment variables. The command
   uses these values to start an inbound agent on a new instance.
4. The agent connects to Jenkins and runs one build.
5. When the build finishes, Jenkins removes the node and runs the destroy
   command in the background.

All agents are [inbound agents](https://www.jenkins.io/doc/book/managing/nodes/).
The agent initiates the connection to Jenkins. Each agent has one executor
and runs at most one build. After a controller restart, a Pipeline build
keeps its agent if the agent reconnects automatically. Jenkins destroys
agents that had not yet connected when the controller stopped.

## Quick start with Docker

This example runs each build in a fresh container on the controller host.
The Jenkins service account needs permission to run Docker commands.

1. Check that **Manage Jenkins » System » Jenkins URL** is set to an address
   that containers can reach.
2. Go to **Manage Jenkins » Clouds » New cloud**, enter a name, choose
   **Scripted Cloud**, and create it.
3. Add an agent template:

   | Field | Value |
   |---|---|
   | Name | `docker` |
   | Labels | `docker` |
   | Provision command | see below |
   | Destroy command | `docker rm --force --volumes "$JENKINS_AGENT_NAME"` |

   Provision command:

   ```sh
   docker run --detach --name "$JENKINS_AGENT_NAME" \
     --env JENKINS_URL --env JENKINS_AGENT_NAME --env JENKINS_SECRET --env JENKINS_AGENT_WORKDIR \
     --env JENKINS_WEB_SOCKET=true \
     jenkins/inbound-agent
   ```

4. Run a job that is restricted to the label `docker`. A container appears in
   `docker ps` while the build runs and is gone afterwards.

The [`jenkins/inbound-agent`](https://hub.docker.com/r/jenkins/inbound-agent)
image reads these environment variables directly, so the container needs no
arguments. With `JENKINS_WEB_SOCKET=true`, the agent connects over the Jenkins
HTTP(S) port. To use the TCP port for inbound agents, enable it under
**Manage Jenkins » Security » Agents** and omit `JENKINS_WEB_SOCKET=true`.

## The commands

Both commands run **on the controller** as the Jenkins service account.
Jenkins runs scripts with `sh -e` by default, so a failed command can end the
script. On Windows, Jenkins uses `cmd /c`. Start a script with `#!` to use
another interpreter.

### Environment variables

Both commands inherit the Jenkins process environment. Jenkins also sets the
following variables.

| Variable | Value | Provision | Destroy |
|---|---|:-:|:-:|
| `JENKINS_URL` | The Jenkins URL from the system configuration | ✓ | ✓ |
| `JENKINS_AGENT_NAME` | The name of the agent, unique among all agents | ✓ | ✓ |
| `JENKINS_AGENT_WORKDIR` | The remote root directory of the template | ✓ | ✓ |
| `JENKINS_SECRET` | The secret the agent uses to authenticate | ✓ | |
| `JENKINS_CLOUD_NAME` | The name of the cloud | ✓ | ✓ |
| `JENKINS_TEMPLATE_NAME` | The name of the template | ✓ | ✓ |
| `JENKINS_AGENT_LABELS` | The labels of the template | ✓ | ✓ |

Download `agent.jar` from `${JENKINS_URL}jnlpJars/agent.jar`. To connect over
WebSocket, run the following command on the instance. Omit `-webSocket` to
use the TCP port for inbound agents.

```sh
java -jar agent.jar -url "$JENKINS_URL" -name "$JENKINS_AGENT_NAME" \
  -secret "$JENKINS_SECRET" -webSocket -workDir "$JENKINS_AGENT_WORKDIR"
```

If agents use a different address to reach Jenkins, such as an internal host
name, use that address in your commands instead of `$JENKINS_URL`.

Agent names contain only lower-case letters, digits, and hyphens. You can
use them as container names, virtual machine names, or DNS host names.

### Credentials

Under **Credentials**, select a Jenkins credential and enter a variable name
for each binding. As with `credentials()` in Declarative Pipeline, the
credential type determines which environment variables Jenkins sets for both
commands. The table uses `X` as the variable name.

| Type of credential | Variables |
|---|---|
| Secret text | `X`: the secret |
| Secret file | `X`: the path of a copy of the file |
| Username with password | `X`: `username:password`<br>`X_USR`: the username<br>`X_PSW`: the password |
| SSH username with private key | `X`: the path of a file with the private key<br>`X_USR`: the username<br>`X_PSW`: the passphrase, empty if the key has none |

- Jenkins looks up each credential every time a command runs. If you rotate a
  credential after provisioning, the destroy command uses the new value.
- Both commands run as Jenkins and can use credentials with **System** scope.
  Use this scope to prevent jobs from accessing the credential.
- Jenkins stores credential files in a separate directory under
  `$JENKINS_HOME/scripted-cloud`, outside the command's working directory.
  Only the Jenkins service account can read them on Unix. On Windows, they
  inherit the directory's permissions. Jenkins deletes the files when the
  command finishes or, if interrupted by a shutdown, when Jenkins restarts.
- Jenkins replaces secrets in command output with `****`. It masks usernames
  only if the credential marks them as secret. Masking does not cover
  multiline secrets, secret file contents, or private keys.
- On Windows, `cmd` expands `%X%` before parsing the command line. An `&` or
  `|` in the value can cause `cmd` to run an unintended command. Begin the
  script with `@setlocal EnableDelayedExpansion` and use `!X!` instead.
- If a credential is missing or has an unsupported type, Jenkins skips the
  command and reports a failure. Provisioning fails before it creates any
  resources. For cleanup failures, Jenkins retries every few minutes and
  displays the reason under **Manage Jenkins » Scripted Cloud orphaned
  instances**.
- Use letters, digits, and underscores in variable names. Names cannot start
  with a digit or the reserved prefix `JENKINS_`.

### Rules for the provision command

- The provision command can finish before the agent connects. Jenkins then
  waits up to the template's connect timeout. If the agent connects first,
  Jenkins waits for the command to succeed before assigning a build.
- Provisioning fails if the command exits with a non-zero code or exceeds the
  command timeout. On timeout, Jenkins terminates the command and its child
  processes. In either case, Jenkins removes the node, runs the destroy
  command, and provisions another agent if builds are still waiting.
- Each agent has its own working directory on the controller. Save any data
  the destroy command needs here, such as an instance ID. Jenkins keeps the
  directory until cleanup succeeds. On Unix, only the Jenkins service account
  can access it. On Windows, it inherits the permissions of `$JENKINS_HOME`.
- Redirect the output of background processes to a file so they do not keep
  the provision command's standard output open.
- If Jenkins stops while the command is running, the command can continue to
  run. When Jenkins restarts, it removes the agent. Before running the destroy
  command, Jenkins terminates any remaining processes that have the provision
  command's `JENKINS_PROVISION_COOKIE` in their environment. Jenkins also
  performs this check after a timeout.
- Jenkins masks the agent secret in command output and runs the script without
  `-x`. If you add `set -x`, avoid expanding `$JENKINS_SECRET` on a command line.

### Rules for the destroy command

- Jenkins runs the destroy command whenever it removes an agent. This includes
  agents that finished a build, never received a build, or were deleted by a
  user. Cleanup also runs if provisioning fails, times out, or is interrupted.
  **The destroy command must succeed even if provisioning created no resources
  or only some of them.**
- The destroy command runs in the same working directory as the provision
  command.
- Jenkins uses the template's current destroy command, credentials, and
  command timeout. Changes apply to existing agents, including those awaiting
  cleanup.
- Wait for cleanup to finish before renaming or deleting a template or cloud.
  Jenkins needs both names to find the destroy command. If either name is
  missing, Jenkins lists the affected instances as
  [orphaned](#orphaned-instances) until you restore the original names and
  cleanup succeeds. Set the template's instance cap to 0 to stop provisioning
  new agents while you wait.
- Cleanup runs in the background after Jenkins removes the node. Jenkins can
  clean up several instances at once.
- If the command exits with a non-zero code, Jenkins retries every five
  minutes until it succeeds. To change the interval, set the system property
  `org.jenkinsci.plugins.scripted_cloud.GarbageCollection.recurrencePeriod`
  in seconds. The instance counts against the instance caps until cleanup
  succeeds.
- Jenkins logs the command output in the system log on the first failure and
  whenever the failure reason changes. For the output of periodic retries, see
  `$JENKINS_HOME/logs/tasks/Garbage collection of orphaned Scripted Cloud agents.log`.

### Example: virtual machines

The provision command saves the VM ID in the working directory. If provisioning
stops before it saves the ID, the destroy command looks up the VM by name.

```sh
# Provision
cat > user-data <<EOF
#!/bin/sh
curl -fsSO "${JENKINS_URL}jnlpJars/agent.jar"
exec java -jar agent.jar -url "$JENKINS_URL" -name "$JENKINS_AGENT_NAME" -secret "$JENKINS_SECRET" \
  -webSocket -workDir "$JENKINS_AGENT_WORKDIR"
EOF
mycloud vm create --name "$JENKINS_AGENT_NAME" --image jenkins-agent --user-data user-data --print-id > vm-id
```

```sh
# Destroy
if [ -s vm-id ]; then
  mycloud vm delete --id "$(cat vm-id)" --ignore-missing
else
  # The provision command did not get as far as writing the ID.
  mycloud vm delete --name "$JENKINS_AGENT_NAME" --ignore-missing
fi
```

This example includes the agent secret in the VM's user data. On many clouds,
any process on the VM can read that data, including builds. The next example
shows how to pass the secret over SSH instead.

### Example: a hypervisor reached over SSH

Bind an SSH key to `HV`. Save the hypervisor's host key in `known_hosts`
format and bind the file to `HV_HOSTS` as a secret file.

```sh
# Provision
ssh -i "$HV" -o IdentitiesOnly=yes -o BatchMode=yes \
    -o StrictHostKeyChecking=yes -o UserKnownHostsFile="$HV_HOSTS" \
    "$HV_USR@hypervisor.example.com" sh -es <<EOF
exec 9> "$JENKINS_AGENT_NAME.lock"
flock 9
umask 077
cat > "$JENKINS_AGENT_NAME.env" <<'ENV'
JENKINS_URL=$JENKINS_URL
JENKINS_AGENT_NAME=$JENKINS_AGENT_NAME
JENKINS_SECRET=$JENKINS_SECRET
JENKINS_AGENT_WORKDIR=$JENKINS_AGENT_WORKDIR
ENV
virt-clone --original jenkins-agent --name "$JENKINS_AGENT_NAME" --auto-clone
virt-customize --domain "$JENKINS_AGENT_NAME" --upload "$JENKINS_AGENT_NAME.env:/etc/jenkins-agent.env"
virsh start "$JENKINS_AGENT_NAME"
EOF
```

```sh
# Destroy
ssh -i "$HV" -o IdentitiesOnly=yes -o BatchMode=yes \
    -o StrictHostKeyChecking=yes -o UserKnownHostsFile="$HV_HOSTS" \
    "$HV_USR@hypervisor.example.com" sh -es <<EOF
exec 9> "$JENKINS_AGENT_NAME.lock"
flock 9
virsh list > /dev/null
virsh destroy "$JENKINS_AGENT_NAME" || true
if virsh dominfo "$JENKINS_AGENT_NAME" > /dev/null 2>&1; then
  virsh undefine "$JENKINS_AGENT_NAME" --remove-all-storage
fi
rm -f "$JENKINS_AGENT_NAME.env" "$JENKINS_AGENT_NAME.lock"
EOF
```

- The controller expands the variables and sends the script to the hypervisor
  over standard input. This keeps secrets off the command line on both hosts.
- Stopping the provision command terminates the local `ssh` client. The remote
  script may continue running. The lock makes the destroy command wait for
  the script to finish before checking for the VM.
- `virsh list` fails if libvirt is unreachable. Without this check, the
  destroy command could incorrectly assume the VM had been deleted, and
  Jenkins would stop retrying cleanup.
- Keep `StrictHostKeyChecking=yes` so SSH verifies the hypervisor's identity
  before sending the agent secret.
- If the key has a passphrase, omit `BatchMode` and use the following script
  to supply the passphrase to `ssh` (OpenSSH 8.4 or newer).

  ```sh
  printf '#!/bin/sh\nprintf "%%s\\n" "$HV_PSW"\n' > askpass
  chmod 700 askpass
  export SSH_ASKPASS="$PWD/askpass" SSH_ASKPASS_REQUIRE=force
  ```

## Configuration

### Cloud

| Field | Meaning |
|---|---|
| Name | The name of the cloud. |
| Instance cap | Maximum number of concurrent agents for this cloud, including agents being provisioned and instances awaiting cleanup. The default is 100. Set to 0 to disable provisioning. |
| Agent templates | Jenkins uses the first template that matches the requested label and has capacity. |

### Agent template

| Field | Meaning |
|---|---|
| Name | Prefix of the agent names. Lower-case letters, digits, and hyphens. Unique within the cloud. |
| Labels | Labels of the agents. |
| Usage | By default, agents run only builds that request a matching label. You can also allow builds that specify no label. |
| Provision command, Destroy command | See [The commands](#the-commands). |
| Credentials | [Credentials](#credentials) to pass to both commands as environment variables. |
| Remote root directory | The directory on the agent where builds run. Defaults to `/home/jenkins/agent`. |
| Instance cap | Maximum number of concurrent agents for this template, counted the same way as for the cloud. Leave blank (the default) to use only the cloud limit. Set to 0 to disable this template. |
| Command timeout | How long each command can run. Defaults to 600 seconds. |
| Connect timeout | How long Jenkins waits for the agent to connect after the provision command finishes. Defaults to 300 seconds. |
| Node properties | Settings such as environment variables and tool locations for agents. |

If an agent never receives a build, Jenkins removes it after an idle period.
Jenkins adds the command and connect timeouts, rounds up to the next whole
minute, and adds one minute. With the default timeouts, the idle period is
16 minutes.

### Configuration as code

```yaml
jenkins:
  clouds:
    - scriptedCloud:
        name: "docker"
        instanceCap: 10
        templates:
          - name: "docker"
            labelString: "docker"
            provisionCommand: |
              docker run --detach --name "$JENKINS_AGENT_NAME" \
                --env JENKINS_URL --env JENKINS_AGENT_NAME --env JENKINS_SECRET --env JENKINS_AGENT_WORKDIR \
                --env JENKINS_WEB_SOCKET=true \
                jenkins/inbound-agent
            destroyCommand: |
              docker rm --force --volumes "$JENKINS_AGENT_NAME"
            credentials:
              - variable: "REGISTRY"
                credentialsId: "registry-login"
```

Templates also support `mode` (`NORMAL` or `EXCLUSIVE`), `remoteFS`,
`instanceCap`, `commandTimeout`, `connectTimeout`, and `nodeProperties`.

## How many agents are provisioned

By default, Scripted Cloud requests agents as soon as builds enter the queue.
For each label, Jenkins counts the waiting builds and subtracts the number of
matching agents that are available or already starting. It excludes builds
held in the queue because Jenkins is preparing to shut down.

Each agent counts against the instance caps from the time Jenkins plans it
until cleanup succeeds. Every cloud requires a cap, which defaults to 100 in
both the UI and Configuration as Code. When choosing a cap, consider the cost
of each agent and how many commands the controller can run at once.

To use the standard Jenkins provisioning strategy, start Jenkins with
`-Dorg.jenkinsci.plugins.scripted_cloud.disableNoDelayProvisioning=true`.
Jenkins then waits for sustained demand, which can take tens of seconds.
It may request an extra agent while others are starting. Jenkins removes
unused agents after the [idle period](#agent-template).

## Troubleshooting

### Provisioning failures

Open the log on the agent's page to see the provision command's output.
If provisioning fails, Jenkins removes the agent and its log. Look in the
Jenkins system log for a warning from `org.jenkinsci.plugins.scripted_cloud`
with the command output. The system log also includes warnings for
[destroy command failures](#rules-for-the-destroy-command).

**Manage Jenkins » Cloud Statistics** shows recent launch times and reasons
for failures. For command output, use the logs.

### Orphaned instances

If builds are waiting even though few agents are running, check **Manage
Jenkins » Scripted Cloud orphaned instances**. Jenkins has removed these
agents, but their instances still count against the instance caps until
cleanup completes. The page shows the most recent cleanup failure for each
instance.

- **Retry now** runs the destroy command immediately in the background.
- **Forget** deletes the agent record and working directory without running
  the destroy command. Jenkins stops retrying cleanup. Use this option only
  after you verify that the instance and its resources have been removed.

If a template is missing, restore it under its original name in the original
cloud, or remove the resources manually and select **Forget**.

Jenkins keeps each agent's working directory in
`$JENKINS_HOME/scripted-cloud/<agent name>/`. The adjacent `<agent name>.xml`
file records the cloud and template names. Jenkins reads these records at
startup. Do not edit or delete them while Jenkins is running.

### Configuration errors

Jenkins validates the configuration when you save it or load it as code.
Instance caps must be zero or greater and timeouts must be positive. Each
template needs a valid name and a provision command.

## Security

- Only users with **Overall/Administer** permission can configure commands
  and credential bindings. Both commands run on the controller with the
  permissions of the Jenkins service account.
- Agent settings are read-only for all users. Users who can create nodes can
  submit a node definition that triggers an existing template's provision
  command, just as a build can by requesting a matching label. Node
  definitions cannot specify commands or credentials. Jenkins looks up the
  provision command using the template named by the node. For cleanup, it
  uses the cloud and template names recorded in `$JENKINS_HOME`.
- Jenkins passes [credentials](#credentials) through environment variables and
  temporary files. Masking reduces accidental exposure in command output.
  A script can still disclose secrets deliberately, and processes running
  under the same account may be able to read each other's environment.
- Anyone with `JENKINS_SECRET` can connect as that agent. Jenkins passes it
  to the provision command as an environment variable and masks it in the
  output. Keep it out of publicly readable locations, including VM metadata
  accessible to builds.

## Upgrading from 0.x

This release breaks compatibility with 0.x. Jenkins can no longer load
Scripted Cloud nodes or clouds configured with 0.x, and there is no automatic
migration.

Version 0.x used the node type "Slave virtual computer running under scripted
Cloud" for permanent agents started and stopped by scripts. After the upgrade,
Jenkins reports these nodes and the old "scripted Cloud" entry as unreadable
data under **Manage Jenkins » Manage Old Data**.

1. Before upgrading, save the start and stop scripts for each node.
2. After upgrading, create a cloud with one template per machine type.
3. Adapt the start script for the provision command and the stop script for
   the destroy command. Replace `SCVM_*` variables with the new
   [environment variables](#environment-variables). Jenkins assigns each
   agent a name and secret at launch. Use `JENKINS_AGENT_NAME` and
   `JENKINS_SECRET` to start the agent.

## Contributing

Refer to our [contribution guidelines](https://github.com/jenkinsci/.github/blob/master/CONTRIBUTING.md).

## License

Licensed under MIT, see [LICENSE](LICENSE.md).
