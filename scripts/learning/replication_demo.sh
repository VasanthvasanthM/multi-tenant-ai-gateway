#!/usr/bin/env bash
#
# Stand up a real Postgres primary + streaming standby by hand, so walsender and
# walreceiver can be seen with `docker exec`.
#
# WHY THIS EXISTS: ReplicaReadIT builds the same topology, but Testcontainers gives
# its containers RANDOM names and destroys them when the test ends. There is no
# window in which to run `docker exec`. These two containers have FIXED names and
# stay up until you remove them.
#
#   ./scripts/learning/replication_demo.sh up
#   ./scripts/learning/replication_demo.sh show
#   ./scripts/learning/replication_demo.sh down
#
set -euo pipefail

NET=pgrepl-demo
PRIMARY=pg-primary
STANDBY=pg-standby
IMAGE=postgres:17-alpine
PGUSER=test
PGDB=shard

die() { echo "ERROR: $*" >&2; exit 1; }

up() {
    docker info >/dev/null 2>&1 || die "Docker is not running. Start Docker Desktop first."

    docker network create "$NET" >/dev/null 2>&1 || true

    echo "==> starting the primary"
    docker run -d --name "$PRIMARY" --network "$NET" --network-alias primary \
        -e POSTGRES_USER="$PGUSER" -e POSTGRES_DB="$PGDB" \
        -e POSTGRES_HOST_AUTH_METHOD=trust \
        -p 55432:5432 \
        "$IMAGE" \
        postgres -c wal_level=replica -c max_wal_senders=4 \
                 -c max_replication_slots=4 -c hot_standby=on \
                 -c listen_addresses='*' >/dev/null

    echo "==> waiting for the primary to accept connections"
    for _ in $(seq 60); do
        if docker exec "$PRIMARY" pg_isready -U "$PGUSER" >/dev/null 2>&1; then break; fi
        sleep 1
    done
    docker exec "$PRIMARY" pg_isready -U "$PGUSER" >/dev/null \
        || die "the primary never came up"

    # A replication connection matches a "host replication" line ONLY. The image
    # ships "host all all all trust", which does NOT cover it.
    echo "==> allowing replication connections"
    docker exec "$PRIMARY" sh -c \
        'echo "host replication all all trust" >> /var/lib/postgresql/data/pg_hba.conf'
    docker exec "$PRIMARY" psql -U "$PGUSER" -d "$PGDB" -c "SELECT pg_reload_conf()" >/dev/null

    docker exec "$PRIMARY" psql -U "$PGUSER" -d "$PGDB" -c \
        "CREATE TABLE probe (id TEXT PRIMARY KEY, note TEXT NOT NULL)" >/dev/null

    echo "==> cloning the primary into the standby (pg_basebackup -R)"
    docker run -d --name "$STANDBY" --network "$NET" \
        -p 55433:5432 \
        --entrypoint sh \
        "$IMAGE" -c '
            rm -rf /var/lib/postgresql/data/* &&
            pg_basebackup -h primary -p 5432 -U '"$PGUSER"' \
                -D /var/lib/postgresql/data -Fp -Xs -R -w -P &&
            chown -R postgres:postgres /var/lib/postgresql/data &&
            chmod 0700 /var/lib/postgresql/data &&
            exec docker-entrypoint.sh postgres
        ' >/dev/null

    echo "==> waiting for the standby to accept READ-ONLY connections"
    for _ in $(seq 90); do
        if docker logs "$STANDBY" 2>&1 | grep -q "ready to accept read.only connections"; then
            break
        fi
        sleep 1
    done
    docker logs "$STANDBY" 2>&1 | grep -q "ready to accept read.only connections" \
        || { docker logs "$STANDBY" 2>&1 | tail -20; die "the standby never came up"; }

    echo
    echo "UP. primary on localhost:55432, standby on localhost:55433"
    echo "Now run:  $0 show"
}

show() {
    echo "=== the two processes nobody started ==="
    echo "--- $PRIMARY ---"
    docker exec "$PRIMARY" sh -c 'ps ax | grep -i "wal" | grep -v grep' || true
    echo "--- $STANDBY ---"
    docker exec "$STANDBY" sh -c 'ps ax | grep -i "wal" | grep -v grep' || true

    echo
    echo "=== each server, asked what it is ==="
    printf 'primary  pg_is_in_recovery = '
    docker exec "$PRIMARY" psql -U "$PGUSER" -d "$PGDB" -tAc "SELECT pg_is_in_recovery()"
    printf 'standby  pg_is_in_recovery = '
    docker exec "$STANDBY" psql -U "$PGUSER" -d "$PGDB" -tAc "SELECT pg_is_in_recovery()"

    echo
    echo "=== the primary side of the connection ==="
    docker exec "$PRIMARY" psql -U "$PGUSER" -d "$PGDB" -x -c \
        "SELECT client_addr, state, sync_state, sent_lsn, replay_lsn
           FROM pg_stat_replication"

    echo "=== the standby side of the connection ==="
    docker exec "$STANDBY" psql -U "$PGUSER" -d "$PGDB" -x -c \
        "SELECT status, sender_host, received_lsn, latest_end_lsn
           FROM pg_stat_wal_receiver"

    echo "=== a write on the primary, read on the standby ==="
    row="demo-$(date +%s)"
    docker exec "$PRIMARY" psql -U "$PGUSER" -d "$PGDB" -c \
        "INSERT INTO probe (id, note) VALUES ('$row', 'x')" >/dev/null
    sleep 1
    printf 'the standby can see it: '
    docker exec "$STANDBY" psql -U "$PGUSER" -d "$PGDB" -tAc \
        "SELECT count(*) FROM probe WHERE id = '$row'"

    echo "=== a write to the standby is refused ==="
    docker exec "$STANDBY" psql -U "$PGUSER" -d "$PGDB" -c \
        "INSERT INTO probe (id, note) VALUES ('nope', 'x')" 2>&1 | grep -i "read-only" \
        || echo "UNEXPECTED: the standby accepted a write"

    echo "=== the lag, exactly as ReplicaLagMonitor measures it ==="
    docker exec "$STANDBY" psql -U "$PGUSER" -d "$PGDB" -tAc \
        "SELECT GREATEST(COALESCE(EXTRACT(EPOCH FROM
             (now() - pg_last_xact_replay_timestamp())), 0), 0) AS lag_seconds"
}

pause_replay() {
    echo "==> pausing replay on the standby (a SICK replica, not a dead one)"
    docker exec "$STANDBY" psql -U "$PGUSER" -d "$PGDB" -c "SELECT pg_wal_replay_pause()"
    for i in 1 2 3 4 5; do
        docker exec "$PRIMARY" psql -U "$PGUSER" -d "$PGDB" -c \
            "INSERT INTO probe (id, note) VALUES ('paused-$i-$(date +%s)', 'x')" >/dev/null
    done
    sleep 3
    printf 'lag while paused: '
    docker exec "$STANDBY" psql -U "$PGUSER" -d "$PGDB" -tAc \
        "SELECT GREATEST(COALESCE(EXTRACT(EPOCH FROM
             (now() - pg_last_xact_replay_timestamp())), 0), 0)"
    echo "==> resuming"
    docker exec "$STANDBY" psql -U "$PGUSER" -d "$PGDB" -c "SELECT pg_wal_replay_resume()"
    sleep 2
    printf 'lag after resume: '
    docker exec "$STANDBY" psql -U "$PGUSER" -d "$PGDB" -tAc \
        "SELECT GREATEST(COALESCE(EXTRACT(EPOCH FROM
             (now() - pg_last_xact_replay_timestamp())), 0), 0)"
}

down() {
    docker rm -f "$STANDBY" "$PRIMARY" >/dev/null 2>&1 || true
    docker network rm "$NET" >/dev/null 2>&1 || true
    echo "removed"
}

case "${1:-}" in
    up)    up ;;
    show)  show ;;
    pause) pause_replay ;;
    down)  down ;;
    *)     echo "usage: $0 {up|show|pause|down}" >&2; exit 2 ;;
esac
