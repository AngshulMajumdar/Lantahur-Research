#!/usr/bin/env bash
set -eu
mkdir -p build
bash mobile/test.sh
python3 -B checks/advisory/run.py
bash checks/temporal/host.sh
python3 -B checks/peers/test_mailbox.py
(cd relay; python3 -B -m unittest test_relay)
