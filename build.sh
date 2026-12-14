#!/bin/bash
set -e
node --check hub-core.js
node --check companion-core.js
node --check hub.js
node --check talk.js
node --check avatar.js
node --check avatar-call.js
node --check progress.js
node --check wake.js
node --check mic.js
python build.py
mkdir -p dist
gofmt -w *.go
GOOS=windows GOARCH=amd64 CGO_ENABLED=0 go build -trimpath -ldflags="-s -w -H=windowsgui" -o dist/Kohaku-Link-2.0.0.exe service.go link.go connect.go assistant.go companion.go archive.go iro.go vault.go windows.go
ls -lh dist/Kohaku-Link*
go build -o check-server service.go link.go connect.go assistant.go companion.go archive.go iro.go vault.go linux.go
