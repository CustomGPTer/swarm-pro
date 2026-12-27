# SPDX-License-Identifier: GPL-3.0-only
# Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
# Forks must keep the torusapps.com credit. See NOTICE.
"""Patch pinned libtorrent's storage units, and give its TLS context the phone's trusted roots. Fail on source drift."""
from pathlib import Path
header = """#include <cstdio>
extern FILE* swarm_open(char const*,char const*);
extern int swarm_unlink_part(char const*);
extern int swarm_move(char const*, char const*, int);
"""
for unit in ["posix_storage", "posix_part_file", "storage_utils"]:
    s = header + Path("lt/src/" + unit + ".cpp").read_text()
    def change(a,b):
        global s
        if s.count(a) != 1: raise RuntimeError(unit + " hook mismatch " + a)
        s = s.replace(a,b)
    if unit == "storage_utils":
        change("move_file(old_path, new_path, ec);", """int const handled = swarm_move(old_path.c_str(), new_path.c_str(), 1);
            if (handled == 2) { copied_files[i] = true; continue; }
            if (handled == 0 || handled == 3) continue;
            if (handled != 1) {
                ec.ec.assign(EACCES, generic_category());
                ec.operation = operation_t::file_rename;
            } else move_file(old_path, new_path, ec);""")
    else:
        s = s.replace("std::fopen(", "swarm_open(").replace("::fopen(", "swarm_open(")
        if unit == "posix_part_file":
            change("remove(p, ec);","if (swarm_unlink_part(p.c_str()) != 0) ec.assign(errno, generic_category()); else ec.clear();")
            change("rename(old_path, new_path, ec);", """int const handled = swarm_move(old_path.c_str(), new_path.c_str(), 0);
            if (handled == 1) rename(old_path, new_path, ec);
            else if (handled != 0 && handled != 3) { ec.assign(EACCES, generic_category()); return; }""")
        else:
            change("rename(old_name, new_path, ec.ec);", """int const handled = swarm_move(old_name.c_str(), new_path.c_str(), 0);
            if (handled == 1) rename(old_name, new_path, ec.ec);
            else if (handled != 0 && handled != 3) ec.ec.assign(EACCES, generic_category());""")
    Path(unit + ".cpp").write_text(s)

# 1.9.4: see swarm_trust.cpp.
s = Path("lt/src/session_impl.cpp").read_text()
a = "\t\tm_ssl_ctx.set_default_verify_paths(ec);\n"
if s.count(a) != 1: raise RuntimeError("session_impl hook mismatch")
s = s.replace(a, a + "\t\tswarm_trust(m_ssl_ctx.native_handle());\n")
Path("session_impl.cpp").write_text("struct ssl_ctx_st;\nextern void swarm_trust(ssl_ctx_st*);\n" + s)
