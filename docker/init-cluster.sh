#!/usr/bin/env bash
set -euo pipefail

# Brings a fresh Couchbase node up to "empty collection ready to use": cluster, bucket,
# scope, collection. Indexes and data are the application's job - see CouchbaseProvisioner
# and PlaceDataSeeder - so that starting the app against any prepared bucket is enough.
# Every step is idempotent; re-running this is safe.

HOST="${COUCHBASE_HOST:-couchbase}"
USER="${COUCHBASE_ADMINISTRATOR_USERNAME}"
PASS="${COUCHBASE_ADMINISTRATOR_PASSWORD}"
BUCKET="${COUCHBASE_BUCKET}"
SCOPE="${COUCHBASE_SCOPE}"
COLLECTION="${COUCHBASE_COLLECTION}"

CLUSTER="${HOST}:8091"

until curl -s -o /dev/null "http://${HOST}:8091/pools"; do
  echo "Waiting for Couchbase to accept connections..."
  sleep 2
done

# Unauthenticated /pools returns "pools":[] pre-init, and 401 (not 200) once a
# cluster admin exists - so an authenticated call is what reliably tells us apart.
if ! curl -sf -u "${USER}:${PASS}" "http://${HOST}:8091/pools/default" > /dev/null 2>&1; then
  echo "Initializing cluster..."
  couchbase-cli cluster-init \
    --cluster "${CLUSTER}" \
    --cluster-username "${USER}" \
    --cluster-password "${PASS}" \
    --cluster-ramsize 1024 \
    --cluster-index-ramsize 512 \
    --cluster-fts-ramsize 512 \
    --services data,index,query,fts \
    --index-storage-setting default
else
  echo "Cluster already initialized."
fi

if ! curl -sf -u "${USER}:${PASS}" "http://${HOST}:8091/pools/default/buckets/${BUCKET}" > /dev/null 2>&1; then
  echo "Creating bucket '${BUCKET}'..."
  couchbase-cli bucket-create \
    --cluster "${CLUSTER}" \
    --username "${USER}" \
    --password "${PASS}" \
    --bucket "${BUCKET}" \
    --bucket-type couchbase \
    --bucket-ramsize 512

  echo "Waiting for bucket to become ready..."
  until curl -sf -u "${USER}:${PASS}" "http://${HOST}:8091/pools/default/buckets/${BUCKET}" > /dev/null; do
    sleep 2
  done
  sleep 3
else
  echo "Bucket '${BUCKET}' already exists."
fi

# The CLI has no "if not exists" flag, so an already-present scope/collection comes
# back as an error - treat that specific one as success rather than noise.
ensure() {
  local label="$1"
  shift
  local output
  if output=$("$@" 2>&1); then
    echo "  ${label}: created"
  elif echo "${output}" | grep -qi "already exists"; then
    echo "  ${label}: already exists"
  else
    echo "  ${label}: FAILED -> ${output}"
    return 1
  fi
}

echo "Ensuring scope '${SCOPE}' and collection '${COLLECTION}'..."
ensure "scope ${SCOPE}" couchbase-cli collection-manage \
  --cluster "${CLUSTER}" --username "${USER}" --password "${PASS}" \
  --bucket "${BUCKET}" --create-scope "${SCOPE}"
ensure "collection ${SCOPE}.${COLLECTION}" couchbase-cli collection-manage \
  --cluster "${CLUSTER}" --username "${USER}" --password "${PASS}" \
  --bucket "${BUCKET}" --create-collection "${SCOPE}.${COLLECTION}"

echo "Couchbase is ready. Start the application to create indexes and seed data."
