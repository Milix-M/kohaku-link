#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p obj
compile_worker_object(){
 local file=$1 target="obj/${1##*/}.o"
 if [ -f "$target" ] && [ "$target" -nt "$file" ] && [ "$target" -nt compile ] && [ -z "$(find src tools -name '*.h' -newer "$target" -print -quit)" ]; then return;fi
 ./compile "$file"
}
export -f compile_worker_object
printf '%s\n' main.cpp tools/serve.cpp src/{,kernels/}*.cpp | xargs -P4 -n1 bash -ec 'compile_worker_object "$1"' _
./compile link
