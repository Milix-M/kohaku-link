// Kohaku Link: run the worker only, with the Linux mmap implementation.
#include <string>
#include "tools/serve.h"
namespace irodori {
std::string model_file(const std::string &arg){return arg;}
}
int main(int argc,char** argv) {
    if(!__builtin_cpu_supports("avx2")||!__builtin_cpu_supports("fma")||!__builtin_cpu_supports("f16c"))return 3;
    if(argc==2 && std::string(argv[1])=="probe")return 0;
    if(argc<3 || std::string(argv[1])!="worker")return 2;
    return irodori::serve(argc,argv);
}
