// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
#include <thread>
#include <vector>
#include <algorithm>
#include <unistd.h>
#include "bridge.inc"

extern "C" JNIEXPORT jint JNICALL Java_uk_jj_swarm_secure_PrivateDisk_probe(JNIEnv* j, jclass, jboolean installed) {
    int failures=0;
    auto check=[&](bool ok,const char* test) {
        fprintf(stderr,"%s %s\n",ok?"PASS":"FAIL",test);
        if (!ok) ++failures;
    };
    if (!installed) {
        check(!swarm_open("public.tmp","w+b") && errno==EACCES, "open before install fails closed");
        check(swarm_unlink_part("before.parts")<0 && errno==EACCES, "unlink before install fails closed");
        return failures;
    }
    const char* name = "folder/文件-ñ-🔐.bin";
    const char* text = "0123456789abcdef";
    char buffer[64]{};
    check(!swarm_open("missing.tmp","r+b") && errno==ENOENT, "missing private file");
    auto f=swarm_open(name,"w+b");
    check(f && fwrite(text,1,16,f)==16 && ftello(f)==16, "non-ASCII and initial write");
    if (!f) return failures+1;
    check(!fseeko(f,5,SEEK_SET) && fread(buffer,1,3,f)==3 && std::memcmp(buffer,"567",3)==0, "seek set");
    check(!fseeko(f,-1,SEEK_CUR) && fread(buffer,1,2,f)==2 && std::memcmp(buffer,"78",2)==0,"seek current");
    check(!fseeko(f,-2,SEEK_END) && fread(buffer,1,5,f)==2 && std::memcmp(buffer,"ef",2)==0 && feof(f) && !ferror(f),"seek end and EOF");
    clearerr(f);
    check(fseeko(f,-5,SEEK_SET)!=0 && errno==EINVAL,"negative seek");
    check(!fseeko(f,32,SEEK_SET) && fwrite("x",1,1,f)==1 && !fseeko(f,16,SEEK_SET) && fread(buffer,1,17,f)==17 &&
          std::all_of(buffer,buffer+16,[](char x){return x==0;}) && buffer[16]=='x',"sparse gap");
    auto other=swarm_open(name,"rb");
    check(other && !fseeko(other,6,SEEK_SET) && fread(buffer,1,1,other)==1 && buffer[0]=='6' && ftello(other)==7 && ftello(f)==33,"independent stream positions");
    if(other) {
        check(fwrite("deny",1,4,other)==0 && ferror(other), "read-only descriptor");
        fclose(other);
    }
    fclose(f);
    for(auto path : {"deny.tmp","negative.tmp"}) {
        check(!swarm_open(path,"w+b") && errno==EIO && access(path,F_OK)!=0,"open failure never falls back to plaintext");
        check(swarm_unlink_part(path)<0 && errno==EIO, "unlink failure");
    }
    f=swarm_open("public.tmp","w+b");
    check(f && fwrite(text,1,16,f)==16 && !fclose(f) && access("public.tmp",F_OK)==0,"explicit public fallback");
    check(!swarm_unlink_part("public.tmp") && access("public.tmp",F_OK)!=0,"public unlink");
    f=swarm_open("short.tmp","w+b");
    check(f && fwrite(text,1,16,f)==16 && !fseeko(f,0,SEEK_SET) && fread(buffer,1,20,f)==16 && feof(f) && !ferror(f) && !memcmp(text,buffer,16),"short reads combine, then EOF");
    if(f) fclose(f);
    // _IONBF glibc fread can request one byte at a time. Exercise the actual
    // JNI callback with a 20-byte request and a fixture capped at three bytes.
    {
        auto p=j->NewByteArray(9);
        j->SetByteArrayRegion(p,0,9,reinterpret_cast<const jbyte*>("short.tmp"));
        Stream direct{p,0,16};
        check(read_stream(&direct,buffer,20)==3 && direct.position==3 && !memcmp(buffer,"012",3),
              "partial JNI reads advance by actual transfer");
        check(read_stream(&direct,buffer,0)==0 && direct.position==3,"empty transfer");
        check(seek_stream(&direct,std::numeric_limits<int64_t>::max(),SEEK_CUR)==-1 && errno==EINVAL && direct.position==3,
              "overflow seek refused");
        j->DeleteLocalRef(p);
    }
    for(auto path : {"io-fails.tmp","badcount.tmp","negative-count.tmp"}) {
        f=swarm_open(path,"w+b");
        check(f && fwrite(text,1,16,f)<16 && ferror(f) && errno==EIO && access(path,F_OK)!=0,"I/O write rejected");
        if(!f) continue;
        clearerr(f);
        check(fread(buffer,1,1,f)==0 && ferror(f) && errno==EIO, "I/O read rejected");
        fclose(f);
    }
    f=swarm_open("short-write.tmp","w+b");
    size_t shortn=f?fwrite(text,1,16,f):0;
    check(f && shortn==16 && !ferror(f) && !fseeko(f,0,SEEK_SET) &&
          fread(buffer,1,16,f)==16 && !memcmp(text,buffer,16),"short writes retried without corruption");
    if(f) fclose(f);
    f=swarm_open("zero-progress.tmp","w+b");
    check(f && !fwrite(text,1,16,f) && ferror(f) && errno==EIO,"zero progress fails without hanging");
    if (f) fclose(f);
    f=swarm_open("little.parts","w+b");
    check(f && fwrite(text,1,16,f)==16 && !fclose(f) && !swarm_unlink_part("little.parts") &&
          !swarm_unlink_part("little.parts") && !swarm_open("little.parts","rb") && errno==ENOENT,"private unlink, idempotent");
    f=swarm_open("active.parts","w+b");
    check(f && fwrite(text,1,16,f)==16 && !fseeko(f,0,SEEK_SET) && !swarm_unlink_part("active.parts") &&
        !fread(buffer,1,1,f) && ferror(f) && errno==EIO,"removed backing store stops existing stream");
    if(f) fclose(f);
    f=swarm_open("large.tmp","w+b");
    std::vector<unsigned char> big(2*1024*1024+19);
    for(size_t i=0;i<big.size();++i) big[i]=(unsigned char)(i*31+5);
    auto written=f?fwrite(big.data(),1,big.size(),f):0;
    fprintf(stderr,"Large write returned %zu/%zu, ferror=%d\n",written,big.size(),f?ferror(f):1);
    check(f && written==big.size() && ftello(f)==(off_t)big.size() && !ferror(f),"single write over 2 MiB");
    if(f) {
        if (written==big.size()) {
            check(!fseeko(f,-16,SEEK_END) && fread(buffer,1,16,f)==16 && !memcmp(big.data()+big.size()-16,buffer,16),"large write tail read");
        }
        fclose(f);
    }
    // Simultaneous native threads exercise JNI attach/detach, one handle each, one backing path.
    f=swarm_open("shared.tmp","w+b");
    if(f) fclose(f);
    std::vector<std::thread> threads;
    std::atomic<int> ok{0};
    for(int i=0;i<8;i++) threads.emplace_back([&,i](){
        auto fd=swarm_open("shared.tmp","r+b");
        if(!fd) return;
        for(int k=0;k<100;k++) {
            int value=1000*i+k, copy=0;
            auto pos=i*8;
            if(fseeko(fd,pos,SEEK_SET) || fwrite(&value,1,sizeof value,fd)!=sizeof value ||
               fseeko(fd,pos,SEEK_SET) || fread(&copy,1,sizeof copy,fd)!=sizeof copy || value!=copy) { fclose(fd); return; }
            ++ok;
        }
        fclose(fd);
    });
    for(auto& t : threads) t.join();
    check(ok==800,"8 attached native workers, 800 mixed operations");
    std::atomic<bool> reattached{false};
    std::thread reattach([&](){
        FILE* prior=swarm_open("shared.tmp","rb"); if(!prior) return;
        if(vm->DetachCurrentThread()!=JNI_OK) return;
        char sample[4];
        reattached=fread(sample,1,4,prior)==4;
        fclose(prior);
    });
    reattach.join();
    check(reattached,"native worker reattached after JVM detach");
    check(!j->ExceptionCheck(),"no pending exception");
    return failures;
}
