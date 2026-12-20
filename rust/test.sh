#!/bin/sh
# Runs every Rust test suite in parallel, including those that need a local
# OpenSSH 10.6+ and mosh-server 1.4.0. Prints only failures and summaries.
cd "$(dirname "$0")" || exit 1
logs=$(mktemp -d)
trap 'rm -rf "$logs"' EXIT
cargo test --workspace --no-run --message-format=json >"$logs/messages" 2>"$logs/build" || { cargo test --workspace --no-run; exit 1; }
grep -o '"executable":"[^"]*"' "$logs/messages" | cut -d'"' -f4 | grep -v '/uniffi' >"$logs/programs"
run() {
    name=$1 directory=$2
    log=$logs/$(echo "$name" | tr -c 'a-z0-9_\n' '-').log
    shift 2
    if (cd "$directory" && exec timeout 120 "$@") >"$log" 2>&1; then echo "ok    $name"; else
        echo "FAIL  $name"
        grep -vE '^test .* ok$' "$log" | tail -60
        touch "$logs/failed"
    fi
}
while read -r program; do
    name=$(basename "$program" | sed 's/-[0-9a-f]*$//')
    case $program in
    */mosh-client/*)
        run "mosh-client/$name" shellock-mosh "$program" &
        for part in "--skip batch_terminal --skip prediction" batch_terminal prediction; do
            # shellcheck disable=SC2086
            run "mosh-client/$name (real server, $part)" shellock-mosh "$program" --ignored $part &
        done
        ;;
    *) run "shellock/$name" shellock-core "$program" & ;;
    esac
done <"$logs/programs"
wait
[ ! -e "$logs/failed" ]
