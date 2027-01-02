#!/usr/bin/env bash
# Daily SQLite backups for the message cache, dashboard and worker delivery journals.
#
# Usage in root user crontab (`sudo crontab -e`):
#   0 4 * * * TELEGRAM_CLEANER_BASE=/root/telegram-cleaner /root/telegram-export-cleaner/.production-current/ops/backup-cache.sh >> /var/log/telegram-cleaner-backup.log 2>&1
#
# Expects the following layout under $BASE:
#   cache/messages.db        — written by python-worker
#   cache/{scheduled-delivery,delivery-finalizations}.db — created on demand by python-worker
#   dashboard/dashboard.db   — written by java-bot
#   backups/                 — created here
#
# Keep $KEEP snapshots per DB and $KEEP complete worker-journal sets.
# sqlite3 .backup performs a WAL-safe atomic snapshot on a live open DB;
# plain cp/rsync can miss WAL pages and yield a corrupted copy.

set -uo pipefail

# Бэкапы содержат сообщения и dashboard.db с ID пользователей — режим 700/600,
# чтобы посторонние локальные пользователи на хосте их не читали.
umask 077

BASE="${TELEGRAM_CLEANER_BASE:-/var/lib/telegram-cleaner}"
# FileChannel uses POSIX record locks on Linux, distinct from flock(1).
# Keep the existing host flock as well for compatibility with older full backups.
if [[ -d "$BASE/dashboard" && ${1:-} != --finance-locked ]]; then
    exec python3 - "$BASE/dashboard/.backup.lock" "$0" <<'PYLOCK'
import fcntl
import os
import sys
try:
    fd = os.open(sys.argv[1], os.O_RDWR | os.O_CREAT | os.O_EXCL, 0o644)
    os.fchmod(fd, 0o644)
except FileExistsError:
    fd = os.open(sys.argv[1], os.O_RDWR | os.O_NOFOLLOW)
fcntl.lockf(fd, fcntl.LOCK_EX)
os.set_inheritable(fd, True)
os.execvp("bash", ["bash", sys.argv[2], "--finance-locked"])
PYLOCK
fi
BACKUPS="$BASE/backups"
# Include sub-second UTC time and PID so a pre-deploy checkpoint cannot be
# overwritten by another deploy or the scheduled backup on the same day.
STAMP="$(date -u +%Y%m%dT%H%M%S.%NZ)-$$"
LOCKFILE="${BACKUP_LOCKFILE:-/var/run/telegram-cleaner-backup.lock}"
KEEP="${BACKUP_KEEP:-3}"

# Bash arithmetic interprets expressions and leading zeros. Require a positive
# decimal integer and reject overflow before writing or deleting anything.
if [[ ! $KEEP =~ ^0*([1-9][0-9]*)$ ]]; then
    echo "FATAL: BACKUP_KEEP must be a positive decimal integer" >&2
    exit 1
fi

KEEP=${BASH_REMATCH[1]}
if (( ${#KEEP} > 19 )) || { (( ${#KEEP} == 19 )) && [[ "$KEEP" > 9223372036854775807 ]]; }; then
    echo "FATAL: BACKUP_KEEP exceeds the signed integer range" >&2
    exit 1
fi

mkdir -p "$BACKUPS" || { echo "[$(date -u +%FT%TZ)] FATAL: mkdir $BACKUPS failed" >&2; exit 1; }
chmod 700 "$BACKUPS" || { echo "[$(date -u +%FT%TZ)] FATAL: chmod 700 $BACKUPS failed" >&2; exit 1; }

# The deploy shell may have passed us an unrelated fd 9.
if ! exec 9> "$LOCKFILE" || ! flock -n 9; then
    echo "[$(date -u +%FT%TZ)] ERROR: cannot open or acquire backup lock $LOCKFILE" >&2
    exit 1
fi

# The one-shot container can outlive the SSH connection and its host lock.
migration_lock="$BASE/cache/.cache-migration/lock"
if [[ -e "$migration_lock" ]]; then
    if ! exec 8< "$migration_lock" || ! flock -n 8; then
        echo "Cache migration active or lock unavailable" >&2
        exit 1
    fi
fi

had_error=0

# integrity_check cannot detect a lost delivery fence or a swapped journal.
# Older workers did not yet have the ACK, backoff and completion tables.
check_worker_journal() {
    python3 - "$1" "$2" <<'PYJOURNAL'
import sqlite3
import sys
from contextlib import closing
from pathlib import Path

path, kind = sys.argv[1:]
schemas = {
    "scheduled-delivery": {
        "scheduled_delivery_parts": "part_key message_ids",
        "scheduled_completions": "task_id owner subscription_id completed_at next_check parts_snapshot",
    },
    "delivery-finalizations": {
        "confirmed_deliveries": "task_id payload",
        "scheduled_delivery_acks": "task_id owner delivery_id",
        "scheduled_ack_retry": "task_id next_attempt conflicts",
    },
}
expected = schemas[kind]
with closing(sqlite3.connect(Path(path).resolve().as_uri() + "?mode=ro", uri=True)) as db:
    objects = dict(db.execute("SELECT lower(name), type FROM sqlite_master WHERE type IN ('table','view')"))
    for name, tables in schemas.items():
        if name != kind and objects.keys() & tables.keys():
            sys.exit("Unexpected tables from " + name)
    for table, fields in expected.items():
        if table not in objects and table not in ("scheduled_delivery_parts", "confirmed_deliveries"):
            continue
        info = list(db.execute("SELECT name, pk FROM pragma_table_info(?) ORDER BY cid", (table,)))
        columns = [name for name, _ in info]
        keys = [name for name, pk in info if pk]
        required = fields.split()
        if table == "scheduled_ack_retry" and "conflicts" not in columns:
            required.pop()  # Added by DeliveryJournal on upgrade.
        if objects.get(table) != "table" or columns != required or keys != required[:1]:
            sys.exit("Invalid journal table " + table)
PYJOURNAL
}

backup_db() (
    local src="$1" name="$2"
    if [[ "$name" == dashboard && ${REQUIRE_DASHBOARD_DB:-1} != 0 && ! -s "$src" ]]; then
        echo "ERROR: missing production dashboard database" >&2
        return 1
    fi
    if [[ ! -f "$src" ]]; then
        echo "[$(date -u +%FT%TZ)] WARN: $src not found, skipping $name"
        return 0
    fi
    if [[ ! -s "$src" ]]; then
        echo "ERROR: empty SQLite source $src" >&2
        return 1
    fi
    src=$(realpath -- "$src") || return 1
    work=$(mktemp -d "$BACKUPS/.${name}.XXXXXXXX") || return 1
    trap 'rm -rf -- "$work"' EXIT
    local tmp="$work/snapshot.db" archive="$work/snapshot.db.gz"
    local out="$BACKUPS/${name}-${STAMP}.db.gz"
    local start=$SECONDS

    # A fixed target avoids interpolating filesystem paths into SQLite commands.
    if ! (cd "$work" && sqlite3 -cmd ".timeout 30000" "$src" ".backup 'snapshot.db'") || [[ ! -s "$tmp" ]]; then
        echo "[$(date -u +%FT%TZ)] ERROR: SQLite backup failed for $name" >&2
        return 1
    fi
    chmod 600 "$tmp" || { echo "[$(date -u +%FT%TZ)] ERROR: chmod 600 failed for $name tmp backup" >&2; return 1; }

    # Integrity check before compressing — catch corruption early.
    # PRAGMA integrity_check returns "ok" or one error per line.
    local integrity
    if ! integrity=$(sqlite3 "$tmp" "PRAGMA integrity_check;" 2>&1) || [[ "$integrity" != "ok" ]]; then
        echo "[$(date -u +%FT%TZ)] ERROR: integrity check failed for $name: $integrity" >&2
        return 1
    fi

    case "$name" in
        scheduled-delivery|delivery-finalizations)
            if ! check_worker_journal "$tmp" "$name"; then
                echo "ERROR: wrong worker journal schema for $name" >&2
                return 1
            fi ;;
    esac

    # A newly initialized, unrelated SQLite file can also pass integrity_check.
    if [[ "$name" == dashboard && ${REQUIRE_DASHBOARD_DB:-1} != 0 ]]; then
        if ! sqlite3 -readonly "$tmp" 'SELECT charge, remaining FROM recap_orders LIMIT 0;'; then
            echo "ERROR: dashboard ledger missing" >&2
            return 1
        fi
        local violations applied migration remaining
        violations=$(sqlite3 -readonly "$tmp" 'SELECT count(*) FROM pragma_foreign_key_check;') || return 1
        if [[ "$violations" != 0 ]]; then
            echo "Dashboard foreign key violations: $violations (table, parent, count)" >&2
            sqlite3 -readonly "$tmp" 'SELECT [table],parent,count(*) FROM pragma_foreign_key_check GROUP BY 1,2;' >&2 || return 1
            local id
            local -a pending=()
            for id in recover-bot-users recover-export-chats; do
                applied=$(sqlite3 -readonly "$tmp" "SELECT count(*) FROM DATABASECHANGELOG WHERE ID='$id' AND AUTHOR='app';") || return 1
                [[ "$applied" == 0 ]] || continue
                migration="$(dirname "$0")/../src/main/resources/db/changelog/$id.sql"
                if [[ ! -s "$migration" ]]; then
                    echo "ERROR: missing recovery migration $id" >&2
                    return 1
                fi
                pending+=("$migration")
            done
            if (( ${#pending[@]} == 0 )); then
                echo "ERROR: dashboard references broken without a pending recovery migration" >&2
                return 1
            fi
            # Rehearse the exact pending Liquibase SQL on the snapshot only.
            # Roll back before compression to retain the pre-upgrade state.
            remaining=$({
                echo 'PRAGMA foreign_keys=ON; BEGIN;'
                cat "${pending[@]}" || exit 1
                echo 'SELECT count(*) FROM pragma_foreign_key_check; ROLLBACK;'
            } | sqlite3 -bail "$tmp") || return 1
            if [[ "$remaining" != 0 ]]; then
                echo "ERROR: dashboard migration leaves $remaining foreign key violations" >&2
                return 1
            fi
            echo "Dashboard recovery verified on snapshot; Liquibase will apply pending migrations"
        fi
    fi

    # Compare the complete decompressed stream with the checked snapshot before
    # publishing it. A valid gzip stream alone might contain the wrong data.
    if ! gzip -c -- "$tmp" > "$archive" || ! gzip -dc -- "$archive" | cmp -s -- "$tmp" -; then
        echo "ERROR: compression or archive verification failed for $name" >&2
        return 1
    fi
    if ! chmod 600 "$archive" || ! mv -T -- "$archive" "$out"; then
        echo "ERROR: cannot publish $out" >&2
        return 1
    fi

    local elapsed=$((SECONDS - start))
    local size
    size=$(du -h "$out" | cut -f1)
    echo "[$(date -u +%FT%TZ)] OK: $name -> $out ($size, ${elapsed}s)"

    rotate_archives "$name" "${name}-*.db.gz" "$out" "$work"
)

rotate_archives() {
    local name="$1" pattern="$2" out="$3" work="$4"
    # Finish listing before deleting anything. Always retain this checkpoint,
    # even if older archives have future mtimes after a clock correction.
    if ! find "$BACKUPS" -maxdepth 1 -type f -name "$pattern" \
            ! -name "${out##*/}" -printf '%T@\t%p\0' | LC_ALL=C sort -z -nr > "$work/rotation"; then
        echo "ERROR: cannot list backups for $name" >&2
        return 1
    fi
    local retained=1 entry old
    while IFS= read -r -d '' entry; do
        if (( retained < KEEP )); then
            ((retained+=1))
            continue
        fi
        old=${entry#*$'\t'}
        if ! rm -f -- "$old"; then
            echo "ERROR: cannot rotate $old" >&2
            return 1
        fi
        echo "[$(date -u +%FT%TZ)] rotated out: $old"
    done < "$work/rotation"
}

# These journals are optional on a fresh worker. Once a journal has appeared
# in a checkpoint its disappearance is not an empty first install. Stage every
# member first; publish and rotate the complete set as one filesystem rename.
backup_worker_journals() (
    local work name src old out="$BACKUPS/worker-journals-$STAMP.tar"
    work=$(mktemp -d "$BACKUPS/.worker-journals.XXXXXXXX") || return 1
    trap 'rm -rf -- "$work"' EXIT
    local -a members=()
    shopt -s nullglob
    for name in scheduled-delivery delivery-finalizations; do
        src="$BASE/cache/$name.db"
        if [[ -L "$src" || ( -e "$src" && ! -f "$src" ) ]]; then
            echo "ERROR: expected worker journal file: $src" >&2
            return 1
        fi
        if [[ ! -e "$src" ]]; then
            for old in "$BACKUPS"/worker-journals-*.tar; do
                tar -tf "$old" > "$work/inventory" || return 1
                if grep -Fxq -- "$name.db.gz" "$work/inventory"; then
                    echo "ERROR: previously backed up worker journal is missing: $src" >&2
                    return 1
                fi
            done
            continue
        fi
        BACKUPS="$work" backup_db "$src" "$name" || return 1
        mv -T -- "$work/$name-$STAMP.db.gz" "$work/$name.db.gz" || return 1
        members+=("$name.db.gz")
    done
    if (( ${#members[@]} == 0 )); then return 0; fi
    tar -cf "$work/set.tar" -C "$work" -- "${members[@]}" &&
        tar -df "$work/set.tar" -C "$work" -- "${members[@]}" &&
        chmod 600 "$work/set.tar" && mv -T -- "$work/set.tar" "$out" || return 1
    echo "[$(date -u +%FT%TZ)] OK: worker journals -> $out"
    rotate_archives "worker journals" 'worker-journals-*.tar' "$out" "$work"
)

backup_db "$BASE/cache/messages.db"      "messages" || had_error=1
backup_db "$BASE/dashboard/dashboard.db" "dashboard" || had_error=1
backup_worker_journals || had_error=1

if [[ "$had_error" -eq 0 ]]; then
    echo "[$(date -u +%FT%TZ)] backup cycle complete"
else
    echo "[$(date -u +%FT%TZ)] backup cycle finished with errors" >&2
    exit 1
fi
