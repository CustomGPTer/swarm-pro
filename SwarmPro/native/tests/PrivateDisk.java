// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.secure;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Desktop fixture for JNI calls. The actual Android Keystore and Kotlin storage are tested separately. */
public final class PrivateDisk {
    static { System.loadLibrary("check"); }
    private static native int installBridge();
    public static int moveNative(byte[] src, byte[] dst, int group) { return 1; }
    private static native int probe(boolean installed);
    private static final Map<String,byte[]> data = new HashMap<>();
    private static long ioCalls, opens;
    private static int maxIo;
    private static final String unicode = "folder/文件-ñ-🔐.bin";

    private static String path(byte[] bytes) {
        String name = new String(bytes, StandardCharsets.UTF_8);
        if (!Arrays.equals(bytes,name.getBytes(StandardCharsets.UTF_8))) throw new IllegalArgumentException("bad encoding");
        return name;
    }
    public static synchronized long openNative(byte[] p, int flag) {
        ++opens;
        String n = path(p);
        if (n.equals("public.tmp")) return -1;
        if (n.equals("deny.tmp")) throw new IllegalStateException("simulated storage failure");
        if (n.equals("negative.tmp")) return -3;
        if (flag == 3) {
            if (!n.endsWith(".parts")) throw new IllegalArgumentException("not a piece store"); data.remove(n);
            return 0;
        }
        if (flag == 2) data.putIfAbsent(n,new byte[0]);
        if (flag < 0 || flag > 2) throw new IllegalArgumentException("invalid flags");
        byte[] old = data.get(n);
        return old == null ? -2 : old.length;
    }
    public static synchronized int ioNative(byte[] p,long pos,byte[] b,int write) {
        ++ioCalls;
        maxIo = Math.max(maxIo,b.length);
        String name=path(p);
        byte[] old=data.get(name);
        if (old==null || name.equals("io-fails.tmp")) throw new IllegalStateException("simulated I/O failure");
        if (name.equals("zero-progress.tmp")) return 0;
        if (name.equals("badcount.tmp")) return b.length+1;
        if (name.equals("negative-count.tmp")) return -1;
        if (pos<0 || pos>8*1024*1024L) throw new IllegalArgumentException("invalid position");
        int i=(int)pos;
        if (write == 0) {
            int used=Math.min(b.length,Math.max(0,old.length-i));
            if (name.equals("short.tmp")) used=Math.min(used,3);
            if (used>0) System.arraycopy(old,i,b,0,used);
            return used;
        }
        if (write != 1) throw new IllegalArgumentException("invalid mode");
        int count = name.equals("short-write.tmp") ? Math.min(3,b.length) : b.length;
        if (old.length<i+count) data.put(name,old=Arrays.copyOf(old,i+count));
        System.arraycopy(b,0,old,i,count);
        return count;
    }
    public static void main(String[] args) {
        int fail=probe(false);
        if (installBridge()!=19 || installBridge()!=19) throw new AssertionError("installation");
        fail+=probe(true);
        if (!data.containsKey(unicode)) throw new AssertionError("UTF-8 path");
        if (maxIo>1024*1024) throw new AssertionError("unbounded call");
        byte[] large=data.get("large.tmp");
        if (large!=null && large.length==2*1024*1024+19) {
            for (int j=0;j<large.length;j++) if (large[j]!=(byte)(j*31+5)) throw new AssertionError("corruption at "+j);
            System.out.println("PASS all large-write bytes verified");
        }
        System.out.println("JNI opens="+opens+" I/O calls="+ioCalls+" max payload="+maxIo+" failures="+fail);
        if (fail>0) throw new AssertionError("native smoke failure");
    }
}
