# On-Demand Local Jenkins Fixture Instance

Spins up a non-root Jenkins LTS instance bound strictly to `127.0.0.1:18080` under `--prefix=/jenkins` with:
- Standalone pipeline jobs: `Platform/CI-Service-A`, `Platform/Service-A-E2E`, `Platform/Unbuilt-Branch`, `Platform/Remote-Trigger-Test`
- Multibranch pipeline job: `Platform/Service-A-MB` backed by a local bare Git repo containing 8 branches: `main`, `feature/x`, `fix#12`, `rel/1.0+b`, `feature/add(x)`, `team/@scope/pkg`, `a=b,c`, and `feature/übung`
- Pre-provisioned local user `jdoe` with a freshly generated API token at `/tmp/jdoe.token` inside the container (anonymous read disabled)

## Usage

```bash
# Start on demand
docker compose -f spike/jenkins/docker-compose.yml up -d --build --wait

# Read the generated API token for `jdoe`
docker exec jks-dev-jenkins cat /tmp/jdoe.token

# Stop and remove ephemeral state
docker compose -f spike/jenkins/docker-compose.yml down -v
```
