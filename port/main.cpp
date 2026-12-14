// Kohaku adapter, 2026-12-14. Run the local worker only.
#include <string>
#include <vector>
#include <cstdio>
#include <io.h>
#include <fcntl.h>
#include <windows.h>
#include "tools/serve.h"
namespace irodori {
std::string model_file(const std::string &arg) { return arg; }
}
int wmain(int argc, wchar_t **args){
    _setmode(_fileno(stdout),_O_BINARY);
    _setmode(_fileno(stdin),_O_BINARY);
    std::vector<std::string> utf(argc);
    std::vector<char*> av(argc+1,nullptr);
    for(int i=0;i<argc;i++){
        int len=WideCharToMultiByte(CP_UTF8,0,args[i],-1,nullptr,0,nullptr,nullptr);
        utf[i].resize(len);
        WideCharToMultiByte(CP_UTF8,0,args[i],-1,utf[i].data(),len,nullptr,nullptr);
        av[i]=utf[i].data();
    }
    if(!__builtin_cpu_supports("avx2")||!__builtin_cpu_supports("fma")||!__builtin_cpu_supports("f16c"))return 3;
    if(argc==2 && std::string(av[1])=="probe")return 0;
    if(argc<3 || std::string(av[1])!="worker")return 2;
    return irodori::serve(argc,av.data());
}
