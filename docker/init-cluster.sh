#!/usr/bin/env bash
set -euo pipefail

HOST="${COUCHBASE_HOST:-couchbase}"
USER="${COUCHBASE_ADMINISTRATOR_USERNAME}"
PASS="${COUCHBASE_ADMINISTRATOR_PASSWORD}"
BUCKET="${COUCHBASE_BUCKET}"
SCOPE="${COUCHBASE_SCOPE}"
COLLECTION="${COUCHBASE_COLLECTION}"
FTS_DIR="${FTS_DIR:-/init/fts}"

CLUSTER="${HOST}:8091"
QUERY_URL="http://${HOST}:8093/query/service"
FTS_URL="http://${HOST}:8094/api/index"

# Runs a N1QL statement, echoing the server's status. Retries while the query or
# index service is still coming up (they lag behind the cluster being "healthy").
run_query() {
  local statement="$1"
  local label="$2"
  local response
  for attempt in $(seq 1 20); do
    response=$(curl -s -u "${USER}:${PASS}" -X POST "${QUERY_URL}" \
      --data-urlencode "statement=${statement}" || true)
    if echo "${response}" | grep -q '"status": "success"'; then
      echo "  ${label}: ok"
      return 0
    fi
    echo "  ${label}: not ready (attempt ${attempt}/20), retrying..."
    sleep 3
  done
  echo "  ${label}: FAILED after 20 attempts"
  echo "  last response: ${response}"
  return 1
}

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

KEYSPACE="\`${BUCKET}\`.\`${SCOPE}\`.\`${COLLECTION}\`"

echo "Creating GSI indexes..."
run_query "CREATE PRIMARY INDEX IF NOT EXISTS ON ${KEYSPACE}" "primary index"
# Supports the N1QL-side filtering of the search API (category equality + rating range).
run_query "CREATE INDEX IF NOT EXISTS idx_places_category_rating ON ${KEYSPACE}(category, rating)" "idx_places_category_rating"
# rating is the *second* column above, so a rating-only filter cannot use that index and
# would fall back to a full primary scan (measured: 214ms vs 8ms). Hence a leading-rating one.
run_query "CREATE INDEX IF NOT EXISTS idx_places_rating ON ${KEYSPACE}(rating)" "idx_places_rating"

echo "Creating FTS indexes..."
for def in "${FTS_DIR}"/*.json; do
  [ -e "${def}" ] || { echo "  no FTS definitions found in ${FTS_DIR}"; break; }
  name=$(basename "${def}" .json)
  if curl -sf -u "${USER}:${PASS}" "${FTS_URL}/${name}" > /dev/null 2>&1; then
    echo "  ${name}: already exists, skipping"
    continue
  fi
  response=$(curl -s -u "${USER}:${PASS}" -X PUT "${FTS_URL}/${name}" \
    -H "Content-Type: application/json" -d @"${def}")
  if echo "${response}" | grep -q '"status":"ok"'; then
    echo "  ${name}: created"
  else
    echo "  ${name}: FAILED -> ${response}"
  fi
done

echo "Couchbase initialization complete."
