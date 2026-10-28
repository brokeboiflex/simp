#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
test_dir=$(mktemp -d /tmp/simp-flexisip-test.XXXXXX)
test_name="simp-flexisip-test-$$"
network_created=false
cleanup() {
  docker rm -f "$test_name" >/dev/null 2>&1 || true
  if "$network_created"; then docker network rm "$test_name" >/dev/null 2>&1 || true; fi
  rm -rf "$test_dir"
}
trap cleanup EXIT
docker build --platform linux/amd64 -t simp-flexisip:2.6.2 .
python3 prepare.py --host flexisip.test --output "$test_dir"
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj /CN=flexisip.test \
  -addext subjectAltName=DNS:flexisip.test \
  -keyout "$test_dir/tls/privkey.pem" -out "$test_dir/tls/fullchain.pem" >/dev/null 2>&1
# Explicit small subnets also work when Docker Desktop's default pool is full.
for attempt in 1 2 3 4 5; do
  subnet="10.248.$(python3 -c 'import secrets; print(secrets.randbelow(256))').0/24"
  if docker network create --subnet "$subnet" "$test_name" >/dev/null 2>&1; then
    network_created=true
    break
  fi
done
"$network_created" || { echo 'Could not allocate the isolated test network' >&2; exit 1; }
docker run -d --platform linux/amd64 --name "$test_name" --network "$test_name" \
  --network-alias flexisip.test --read-only --cap-drop ALL \
  --security-opt no-new-privileges:true --memory 256m --cpus 0.5 --pids-limit 64 \
  --tmpfs /tmp:size=16m --tmpfs /run:size=1m \
  -v "$test_dir:/etc/flexisip:ro" simp-flexisip:2.6.2 >/dev/null
docker run --rm --platform linux/amd64 --network "$test_name" \
  -v "$test_dir:/etc/flexisip:ro" -v "$PWD/test_proxy.py:/test_proxy.py:ro" \
  --entrypoint python3 simp-flexisip:2.6.2 /test_proxy.py
docker stats "$test_name" --no-stream --format 'Memory: {{.MemUsage}}; CPU sample: {{.CPUPerc}}'
