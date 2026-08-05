#!/bin/bash
# Brings the six nodes of docker-compose.cluster.yml into one cluster and creates the
# bucket. Like the single-node script it stops at an empty bucket - scope, collection,
# indexes and data are the application's job.
#
# Idempotent: re-running it reports what already exists and exits 0.
set -euo pipefail

USER="${COUCHBASE_ADMINISTRATOR_USERNAME:-admin}"
PASS="${COUCHBASE_ADMINISTRATOR_PASSWORD:-password123}"
BUCKET="${COUCHBASE_BUCKET:-demo}"

SEED=172.28.0.11
DATA_NODES=(172.28.0.11 172.28.0.12 172.28.0.13)
SEARCH_NODES=(172.28.0.14 172.28.0.15 172.28.0.16)

# Quotas are per service and apply on every node running that service, so these are the
# per-node figures. The search quota is deliberately generous: building several indexes at
# once is what runs out of memory, and it stalls silently when it does.
DATA_QUOTA=2048
INDEX_QUOTA=1024
SEARCH_QUOTA=2048
BUCKET_QUOTA=1024

# A node answers /pools long before it can accept cluster operations.
wait_for_node() {
  for _ in $(seq 1 60); do
    if curl -s -o /dev/null "http://$1:8091/pools"; then return 0; fi
    sleep 2
  done
  echo "Node $1 never came up." >&2
  exit 1
}

initialised() {
  curl -sf -u "${USER}:${PASS}" "http://${SEED}:8091/pools/default" > /dev/null 2>&1
}

for node in "${DATA_NODES[@]}" "${SEARCH_NODES[@]}"; do
  wait_for_node "$node"
done
echo "All six nodes are answering."

if ! initialised; then
  echo "Initialising the cluster on ${SEED} (data,index,query)..."
  couchbase-cli cluster-init \
    --cluster "${SEED}" \
    --cluster-username "${USER}" \
    --cluster-password "${PASS}" \
    --cluster-ramsize "${DATA_QUOTA}" \
    --cluster-index-ramsize "${INDEX_QUOTA}" \
    --cluster-fts-ramsize "${SEARCH_QUOTA}" \
    --services data,index,query \
    --index-storage-setting default
else
  echo "Cluster already initialised."
fi

# server-add is not idempotent - it fails on a node that is already in the cluster - so
# ask the cluster who it knows about first.
known_nodes() {
  curl -sf -u "${USER}:${PASS}" "http://${SEED}:8091/pools/default" \
    | grep -o '"hostname":"[^"]*"' | cut -d'"' -f4 | cut -d: -f1
}

add_node() {
  local node="$1" services="$2"
  if known_nodes | grep -qx "$node"; then
    echo "Node ${node} is already in the cluster."
    return
  fi
  echo "Adding ${node} (${services})..."
  couchbase-cli server-add \
    --cluster "${SEED}" \
    --username "${USER}" \
    --password "${PASS}" \
    --server-add "${node}" \
    --server-add-username "${USER}" \
    --server-add-password "${PASS}" \
    --services "${services}"
}

for node in "${DATA_NODES[@]:1}"; do
  add_node "$node" data,index,query
done
for node in "${SEARCH_NODES[@]}"; do
  add_node "$node" fts
done

if [ "$(known_nodes | wc -l)" -lt 6 ] || \
   curl -sf -u "${USER}:${PASS}" "http://${SEED}:8091/pools/default" | grep -q '"clusterMembership":"inactiveAdded"'; then
  echo "Rebalancing..."
  couchbase-cli rebalance --cluster "${SEED}" --username "${USER}" --password "${PASS}" --no-progress-bar
else
  echo "Cluster is balanced."
fi

if ! curl -sf -u "${USER}:${PASS}" "http://${SEED}:8091/pools/default/buckets/${BUCKET}" > /dev/null 2>&1; then
  echo "Creating bucket '${BUCKET}' (1 replica across the three data nodes)..."
  couchbase-cli bucket-create \
    --cluster "${SEED}" \
    --username "${USER}" \
    --password "${PASS}" \
    --bucket "${BUCKET}" \
    --bucket-type couchbase \
    --bucket-ramsize "${BUCKET_QUOTA}" \
    --bucket-replica 1 \
    --wait
else
  echo "Bucket '${BUCKET}' already exists."
fi

echo
echo "Cluster ready:"
curl -s -u "${USER}:${PASS}" "http://${SEED}:8091/pools/default" \
  | tr ',' '\n' | grep -E '"hostname"|"services"' || true
echo
echo "Start the application against it, for example:"
echo "  COUCHBASE_CONNECTION_STRING=couchbase://${DATA_NODES[0]},${DATA_NODES[1]},${DATA_NODES[2]} \\"
echo "    COUCHBASE_FTS_INDEX_PARTITIONS=${#SEARCH_NODES[@]} COUCHBASE_FTS_NUM_REPLICAS=1 ./gradlew bootRun"
