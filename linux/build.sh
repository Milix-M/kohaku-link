#!/bin/bash
set -eu
cd "$(dirname "$0")/.."
mkdir -p linux/dist
bash linux/native.sh
python linux/bundle.py
gofmt -w headless.go wan.go
CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -tags headless -trimpath -ldflags="-s -w" -o linux/dist/kohaku-server headless.go wan.go link.go iro.go connect.go assistant.go companion.go archive.go
