#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-only
# Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
# Forks must keep the torusapps.com credit. See NOTICE.
# Linux glibc test of the real Kotlin encrypted storage implementation and JNI.
# Uses a stub context, media class and test key provider. No physical device is involved.
set -eu
umask 077
N=$(cd "$(dirname "$0")/.." && pwd)
K="$N/../app/src/main/java/uk/jj/swarm"
G="$GRADLE_HOME/lib"
: "${JAVA_HOME:?Set JAVA_HOME to a JDK}"
export PATH="$JAVA_HOME/bin:$PATH"
A="$ANDROID_HOME/platforms/android-36/android.jar"
D=$(mktemp -d /tmp/private19-XXXXXX)
trap 'rm -rf -- "$D"' EXIT
cd "$D"
CP="$G/kotlin-stdlib-2.0.21.jar:$G/junit-4.13.2.jar:$(find "$G" -name 'hamcrest*.jar'|head -1)"
mkdir classes
java -Xmx360m -XX:ActiveProcessorCount=2 -cp "$G/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -jvm-target 17 -no-reflect -no-stdlib -classpath "$CP:$A" -d classes "$K"/secure/{PrivateDisk,Crypto,VaultItemKeys}.kt "$K/LegacyErase.kt"
mkdir -p android/{os,content,media}
cat >android/os/Build.java <<'JAVA'
package android.os; public class Build {public static String FINGERPRINT="robolectric";}
JAVA
cat >android/content/Context.java <<'JAVA'
package android.content; import java.io.File;
public class Context {
 public Context getApplicationContext(){return this;}
 public File getFilesDir(){ File f=new File("files").getAbsoluteFile();f.mkdirs();return f;}
 public File getExternalFilesDir(String unused){return new File("external").getAbsoluteFile();}
}
JAVA
cat >android/media/MediaDataSource.java <<'JAVA'
package android.media;
public abstract class MediaDataSource implements java.io.Closeable {
 public abstract int readAt(long n,byte[] b,int o,int l);
 public abstract long getSize();
}
JAVA
cat >Integration.java <<'JAVA'
import uk.jj.swarm.secure.PrivateDisk;
import android.content.Context;
import java.io.*;
import java.nio.file.*;
import java.lang.reflect.Method;
import java.util.*;
public class Integration {
 static native int unlinkPart(byte[] p);
 static native int move(byte[] a,byte[] b, int group);
 static native byte[] transfer(byte[] path,byte[] data, int offset);
 public static void main(String[] args) throws Exception {
  System.loadLibrary("integration");
  Context c=new Context(); PrivateDisk.INSTANCE.init(c);
  Method m=PrivateDisk.class.getDeclaredMethod("installBridge");m.setAccessible(true);
  if(((Integer)m.invoke(null))!=19)throw new Error("bridge");
  File dir=new File(c.getFilesDir(),"Downloads");dir.mkdirs();
  for(String n: new String[]{"folder-🐝-⛵.mkv",".0123456789.parts","payload.jpg"}) {
   File f=new File(dir,n);
   byte[] truth=new byte[3*1024*1024+7]; Random random=new Random(182);
   byte[] p=f.getAbsolutePath().getBytes("UTF-8");
   for(int i=0;i<72;i++){
    byte[] b=new byte[i==0?truth.length:random.nextInt(50000)+1];random.nextBytes(b);
    int off=random.nextInt(truth.length-b.length+1);
    System.arraycopy(b,0,truth,off,b.length);
    byte[] got=transfer(p,b,off);
    if(!Arrays.equals(got,b))throw new Error("Native read/write "+i);
   }
   try(InputStream stream=PrivateDisk.INSTANCE.input(f)){
     if(!Arrays.equals(stream.readAllBytes(),truth)) throw new Error("clear bytes mismatch");
   }
   if(!Arrays.equals(Files.readAllBytes(f.toPath()),new byte[truth.length]))throw new Error("plaintext on disk");
   if(!PrivateDisk.INSTANCE.destroy(f)||f.exists())throw new Error("delete");
   File ext=new File("public").getAbsoluteFile();ext.mkdirs();
   File source=new File(ext,n);
   Files.write(source.toPath(),truth);
   byte[] q=source.getAbsolutePath().getBytes("UTF-8");
   if(transfer(q,new byte[]{42,43},0)!=null)throw new Error("Native write to external file");
   if(!Arrays.equals(Files.readAllBytes(source.toPath()),truth))throw new Error("Public original changed");
   File missing=new File(ext,"absent"+n);
   byte[] missingPath=missing.getAbsolutePath().getBytes("UTF-8");
   if(transfer(missingPath,new byte[]{42},0)!=null||missing.exists())throw new Error("Public file created");
   if(move(q,missingPath,0)!=-1||missing.exists()||!source.exists())throw new Error("Public rename");
   if(n.endsWith(".parts") && (unlinkPart(q)!=-1||!source.exists()))throw new Error("Public deletion");
   System.out.println("PASS "+n+" native public writes, creation and rename refused");
   if(move(q,p,1)!=2 || !source.exists()) throw new Error("group import");
   if(move(p,q,0)!=-1)throw new Error("protected export");
   if(!Arrays.equals(Files.readAllBytes(f.toPath()),new byte[truth.length]))throw new Error("unprotected group copy");
   if(!PrivateDisk.INSTANCE.destroy(f))throw new Error("remove duplicate");
   if(move(q,p,0)!=0 || source.exists())throw new Error("individual import");
   try(InputStream stream=PrivateDisk.INSTANCE.input(f)){
     if(!Arrays.equals(stream.readAllBytes(),truth))throw new Error("move verification");
   }
   if(!PrivateDisk.INSTANCE.destroy(f))throw new Error("remove import");
   System.out.println("PASS "+n+" encrypted JNI 72-write roundtrip, random overlap, removal, group and single import, export blocked");
  }
 }
}
JAVA
python3 - "$N" <<'PY'
from pathlib import Path
import sys
n=Path(sys.argv[1])
s=(n/'swarm_disk.cpp').read_text().replace("fpos_t","int64_t").replace("AttachCurrentThread(&e,","AttachCurrentThread(reinterpret_cast<void**>(&e),").replace('funopen(s,','compat_funopen(s,')
i=s.index('extern "C" JNIEXPORT')
Path('bridge.inc').write_text(s[:i]+(n/'tests/compat.inc').read_text()+s[i:])
PY
cat >check.cpp <<'CPP'
#include "bridge.inc"
#include <vector>
extern "C" JNIEXPORT jint JNICALL Java_Integration_unlinkPart(JNIEnv* e,jclass,jbyteArray a) {
 std::string path(e->GetArrayLength(a),0); e->GetByteArrayRegion(a,0,path.size(),(jbyte*)path.data());
 return swarm_unlink_part(path.c_str());
}
extern "C" JNIEXPORT jint JNICALL Java_Integration_move(JNIEnv* e,jclass,jbyteArray a,jbyteArray b,jint group) {
 std::string src(e->GetArrayLength(a),0); e->GetByteArrayRegion(a,0,src.size(),(jbyte*)src.data());
 std::string dst(e->GetArrayLength(b),0); e->GetByteArrayRegion(b,0,dst.size(),(jbyte*)dst.data());
 return swarm_move(src.c_str(),dst.c_str(),group);
}
extern "C" JNIEXPORT jbyteArray JNICALL Java_Integration_transfer(JNIEnv* e,jclass,jbyteArray p,jbyteArray data,jint off) {
 std::string path(e->GetArrayLength(p),0);e->GetByteArrayRegion(p,0,path.size(),(jbyte*)path.data());
 std::vector<char> buf(e->GetArrayLength(data)); e->GetByteArrayRegion(data,0,buf.size(),(jbyte*)buf.data());
 FILE* f=swarm_open(path.c_str(),"rb+"); if(!f&&errno==ENOENT)f=swarm_open(path.c_str(),"wb+");
 if(!f||fseeko(f,off,SEEK_SET)||fwrite(buf.data(),1,buf.size(),f)!=buf.size()||fclose(f))return nullptr;
 std::fill(buf.begin(),buf.end(),0);
 f=swarm_open(path.c_str(),"rb"); if(!f||fseeko(f,off,SEEK_SET)||fread(buf.data(),1,buf.size(),f)!=buf.size()||fclose(f))return nullptr;
 auto r=e->NewByteArray(buf.size());e->SetByteArrayRegion(r,0,buf.size(),(jbyte*)buf.data());return r;
}
CPP
g++ -O2 -std=c++17 -pthread -fPIC -shared -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -I. check.cpp -o libintegration.so
javac -d classes -cp "classes:$CP:$A" android/*/*.java Integration.java
java -Xcheck:jni -Xmx176m -Djava.library.path=. -cp "classes:$CP:$A" Integration
