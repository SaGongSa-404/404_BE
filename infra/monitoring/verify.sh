#!/usr/bin/env bash
# Copy only versioned configuration. Never use a local state, real project or channel in tests.
set -euo pipefail
cd "$(dirname "$0")"
terraform fmt -check
testdir=$(mktemp -d)
trap 'rm -rf "$testdir"' EXIT
cp ./*.tf .terraform.lock.hcl verify.py "$testdir"
cd "$testdir"
export GOOGLE_OAUTH_ACCESS_TOKEN=offline-test-only
export TF_VAR_project_id=wigul-example TF_VAR_instance_id=1234567890 TF_VAR_channel_id=4567890 TF_VAR_host=api.example.org
terraform init -input=false -backend=false -lockfile=readonly -no-color
terraform validate
for mode in external vm full; do
  terraform plan -input=false -refresh=false -out=check.tfplan -var="mode=$mode" >/dev/null
  terraform show -json check.tfplan > "$mode.json"
done
python3 verify.py
docker run --rm --network none --user "$(id -u):$(id -g)" -v "$testdir:/checks:ro" \
  --entrypoint /bin/promtool prom/prometheus@sha256:63805ebb8d2b3920190daf1cb14a60871b16fd38bed42b857a3182bc621f4996 \
  test rules /checks/test.yml
