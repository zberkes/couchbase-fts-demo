#!/usr/bin/env bash
set -euo pipefail

# Brings a fresh Couchbase node up to an empty bucket - nothing more. The scope, the
# collection, the indexes and the data are the application's job (CouchbaseProvisioner and
# PlaceDataSeeder), which is what lets the same code path work against a Testcontainers
# instance in the tests. Every step is idempotent; re-running this is safe.

HOST="${COUCHBASE_HOST:-couchbase}"
USER="${COUCHBASE_ADMINISTRATOR_USERNAME}"
PASS="${COUCHBASE_ADMINISTRATOR_PASSWORD}"
BUCKET="${COUCHBASE_BUCKET}"

CLUSTER="${HOST}:8091"

until curl -s -o /dev/null "http://${HOST}:8091/pools"; do
  echo "Waiting for Couchbase to accept connections..."
  sleep 2
done

# Unauthenticated /pools returns "pools":[] pre-init, and 401 (not 200) once a
# cluster admin exists - so an authenticated call is what reliably tells us apart.
if ! curl -sf -u "${USER}:${PASS}" "http://${HOST}:8091/pools/default" > /dev/null 2>&1; then
  echo "Initializing cluster..."
  # The FTS quota is 1024, not the 512 the other services get: the app builds three FTS
  # indexes over 20k documents at once, and the herder (which gets 2/3 of the quota) then
  # throttles indexing indefinitely - "indexing over indexQuota" in fts.log, index counts
  # frozen around 17k. Steady-state usage afterwards is ~220 MB.
  couchbase-cli cluster-init \
    --cluster "${CLUSTER}" \
    --cluster-username "${USER}" \
    --cluster-password "${PASS}" \
    --cluster-ramsize 1024 \
    --cluster-index-ramsize 512 \
    --cluster-fts-ramsize 1024 \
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

echo "Couchbase is ready. Start the application to create the collection, indexes and data."
