// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
// Adapt Android funopen to glibc cookie callbacks. Other bridge logic is unchanged.
FILE* compat_funopen(void* stream, int (*readcb)(void*,char*,int),
        int (*writecb)(void*,const char*,int), int64_t (*seekcb)(void*,int64_t,int), int (*closecb)(void*)) {
    cookie_io_functions_t io{};
    io.read=[](void* p,char* out,size_t n)->ssize_t { return read_stream(p,out,(int)n); };
    // glibc fopencookie write callbacks signal an error with zero, Android uses -1.
    if (writecb) io.write=[](void* p,const char* in,size_t n)->ssize_t {
        int used=write_stream(p,in,(int)n); return used < 0 ? 0 : used;
    };
    io.seek=[](void* p,off64_t* off,int whence)->int {
        int64_t position=seek_stream(p,*off,whence); if(position<0) return -1; *off=position; return 0;
    };
    io.close=closecb;
    return fopencookie(stream,writecb ? "r+" : "r",io);
}
