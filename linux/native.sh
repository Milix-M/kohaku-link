#!/bin/bash
set -eu
cd "$(dirname "$0")/.."
mkdir -p linux/obj
build_object(){
 local file=$1 target="linux/obj/${1##*/}.o"
 if [ -f "$target" ] && [ "$target" -nt "$file" ] && [ "$target" -nt linux/native.sh ] && [ -z "$(find port/src port/tools -name '*.h' -newer "$target" -print -quit)" ]; then return;fi
 local flags='-mavx2 -mf16c -mfma'
 case "$file" in
  *avx512*) flags="$flags -mavx512f -mavx512bw -mavx512vl -mavx512bf16 -mavx512vnni";;
  linux/main.cpp) flags=;;
 esac
 g++ -Iport/src -Iport -std=c++17 -O3 -ffp-contract=off $flags -c "$file" -o "$target"
}
export -f build_object
printf '%s\n' linux/{gguf,main}.cpp port/tools/serve.cpp port/src/{,kernels/}*.cpp|grep -v '^port/src/gguf.cpp$' | xargs -P4 -n1 bash -ec 'build_object "$1"' _
g++ -pthread -static -s linux/obj/*.o -o linux/irodori-kohaku
file linux/irodori-kohaku
