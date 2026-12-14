#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p dist
node captions.test.js
node avatar.test.js
node hub.test.js
node weather.test.js
node proximity.test.js
node wake.test.js
node companion.test.js
node personal.test.js
node progress.test.js
node phrases.test.js
node gatecheck.js
bash port/build-worker.sh
python engine.py
bash build.sh
go test service.go link.go connect.go assistant.go companion.go archive.go iro.go vault.go linux.go connect_test.go iro_test.go archive_test.go
(cd android; bash build-apk.sh)
bash linux/build.sh
go test -tags headless headless.go wan.go link.go iro.go connect.go assistant.go companion.go archive.go wan_test.go
python release.py
