#!/usr/bin/env bash
set -euo pipefail
cd /mnt/d/scenic-ticketing-system

echo "=== Applying tuned RabbitMQ/consumer limits & ensuring all 7 containers are healthy ==="
docker compose up -d
for i in $(seq 1 45); do
  unhealthy=$(docker ps --filter "name=ticketing-" --format "{{.Names}} {{.Status}}" | grep -vc "(healthy)" || true)
  if [ "$unhealthy" -eq 0 ]; then
    echo "All 7 containers are HEALTHY!"
    break
  fi
  sleep 2
done
docker exec ticketing-nginx nginx -s reload || true

echo "=== Draining any leftover queue messages from previous aborted run before clean benchmark ==="
for i in $(seq 1 60); do
  rem=$(docker exec ticketing-rabbitmq rabbitmqctl list_queues -q --no-table-headers name messages_ready messages_unacknowledged | awk '$1=="ticket.order.create.queue"{print $2+$3}')
  if [ "${rem:-0}" -eq 0 ]; then
    echo "Queue clean (0 pending)!"
    break
  fi
  echo "  draining leftover messages: $rem"
  sleep 2
done

python3 -u perf/k6/gen_test_tokens.py
python3 -u perf/k6/run_benchmarks.py
