// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.secure

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Wrong PIN and password limits for App lock and the vault.
 *
 * Waits start after the fourth wrong attempt, grow to three hours and use the phone's monotonic clock
 * ([elapsed], which the user cannot change). A restart of the phone does not shorten a wait:
 * when a new boot is detected the wait starts again in full. The record lives in the app's
 * private storage, outside the vault folder, so it is not part of backups.
 */
class Guard(private val file:File,private val elapsed:()->Long,private val bootId:()->Long) {
    /**
     * 1.4: true when the lock record says this record must exist. A missing record then counts as the longest
     * wait, so deleting the record cannot hand back unlimited tries. Set by [Keyring].
     */
    @Volatile var enforced:()->Boolean={false}
    class LockedOut(val remainingMs:Long):IllegalStateException("Too many wrong PINs. Try again in ${describe(remainingMs)}.")
    class Erased:IllegalStateException("Too many wrong attempts. Swarm Pro started erasing private data. Check the cleanup status.")
    companion object {
        const val ERASE_AFTER=10
        /** Wait after the given number of consecutive wrong PINs. */
        fun waitFor(failures:Int):Long=when{
            failures<=3->0L
            failures==4->30_000L
            failures==5->60_000L
            failures==6->5*60_000L
            failures==7->15*60_000L
            failures==8->30*60_000L
            failures==9->60*60_000L
            else->3*60*60_000L
        }
        fun describe(ms:Long):String{val s=((ms+999)/1000).coerceAtLeast(1);return when{
            s<60->"$s seconds"
            s<3600->{val m=(s+59)/60;if(m==1L)"1 minute" else "$m minutes"}
            else->{val h=s/3600;val m=(s%3600+59)/60;(if(h==1L)"1 hour" else "$h hours")+if(m>0)" $m minutes" else ""}
        }}
    }
    private data class State(val failures:Int,val waitMs:Long,val start:Long,val boot:Long,val erase:Boolean)
    private fun read():State=runCatching{val m=file.readLines(Charsets.UTF_8).filter{'=' in it}.associate{it.substringBefore('=') to it.substringAfter('=')};require(m["v"]=="1");State(m.getValue("failures").toInt(),m.getValue("waitMs").toLong(),m.getValue("start").toLong(),m.getValue("boot").toLong(),m.getValue("erase").toBoolean())}.getOrElse{
        // A damaged record must never unlock the limits: treat it as the longest wait.
        // So must a record that has gone missing while the lock expects one (1.4).
        if(file.exists()||runCatching{enforced()}.getOrDefault(true))State(ERASE_AFTER-1,waitFor(ERASE_AFTER),elapsed(),bootId(),false).also{runCatching{write(it)}} else State(0,0,0,-1,false)}
    /** Makes sure the record exists before the lock starts to depend on it. Never resets an existing record. */
    @Synchronized fun ensure(){if(!file.exists())write(State(0,0,0,-1,false));check(file.isFile){"The wrong-PIN record could not be saved"}}
    private fun write(s:State){file.parentFile?.mkdirs();val part=File(file.parentFile,"${file.name}-${UUID.randomUUID()}.partial");try{FileOutputStream(part).use{it.write("v=1\nfailures=${s.failures}\nwaitMs=${s.waitMs}\nstart=${s.start}\nboot=${s.boot}\nerase=${s.erase}\n".toByteArray(Charsets.UTF_8));it.fd.sync()};Files.move(part.toPath(),file.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)}finally{part.delete()}}
    @get:Synchronized val failures:Int get()=read().failures
    @get:Synchronized val eraseEnabled:Boolean get()=read().erase
    @Synchronized fun setErase(on:Boolean){write(read().copy(erase=on))}
    /** Milliseconds until another PIN may be tried; 0 when allowed now. */
    @Synchronized fun remaining():Long{
        val s=read();if(s.waitMs<=0)return 0
        val now=elapsed();val boot=bootId()
        if(boot!=s.boot||now<s.start){write(s.copy(start=now,boot=boot));return s.waitMs}
        return (s.waitMs-(now-s.start)).coerceAtLeast(0)
    }
    @Synchronized fun check(){val r=remaining();if(r>0)throw LockedOut(r)}
    /** Records a wrong attempt. Returns true when the app must start private data erase. */
    @Synchronized fun failed():Boolean{val s=read();val n=s.failures+1;write(State(n,waitFor(n),elapsed(),bootId(),s.erase));return s.erase&&n>=ERASE_AFTER}
    @Synchronized fun succeeded(){val s=read();if(s.failures!=0||s.waitMs!=0L)write(State(0,0,0,-1,s.erase))}
    @Synchronized fun resetAfterErase(){val s=read();write(State(0,0,0,-1,s.erase))}
}
