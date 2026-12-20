// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.check

import java.util.Locale
import kotlin.math.*

/** The original Password Vault rules the Analyzer still uses as one of its three checks. Copied from Password Vault. */
data class Assessment(val bits: Double, val level: Int, val label: String, val advice: String, val online: String, val offline: String)

object PasswordEngine {
    private val common = setOf("password","password1","password123","123456","12345678","123456789","1234567890","qwerty","qwerty123","letmein","welcome","admin","iloveyou","football","monkey","dragon","sunshine","abc123","111111","000000","changeme","princess","master","secret","test123","passw0rd","trustno1","iloveyou1","whatever","zaq12wsx","superman","login","summer","winter","spring","autumn")
    private val keyboard = listOf("0123456789","1234567890","qwertyuiop","asdfghjkl","zxcvbnm","abcdefghijklmnopqrstuvwxyz")
    fun obviousPin(s:String):Boolean=s.toSet().size==1||s.zipWithNext().all{(a,b)->b-a==1}||s.zipWithNext().all{(a,b)->b-a==-1}||
        (1..s.length/2).any{n->s.indices.all{i->s[i]==s[i%n]}}
    private fun cps(value:String)=value.codePoints().toArray().toList()
    private fun dictionaryComponents(p:String,words:Set<String>):Int{
        if(p.length>512||p.length<6||words.isEmpty())return 0
        val dp=IntArray(p.length+1){-1};dp[0]=0
        for(i in p.indices){if(dp[i]<0)continue;for(end in i+3..min(p.length,i+25)){if(p.substring(i,end) in words)dp[end]=max(dp[end],dp[i]+1)}}
        return dp[p.length].coerceAtLeast(0)
    }
    fun assess(password: String, knownBits: Double? = null, words: Set<String> = emptySet()): Assessment {
        if (password.isEmpty()) return Assessment(0.0,0,"Not assessed","Enter or generate a password.","—","—")
        // Normalisation is solely for the defensive estimate; stored/copied text is unchanged.
        val p = java.text.Normalizer.normalize(password,java.text.Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        val comparison=java.text.Normalizer.normalize(p,java.text.Normalizer.Form.NFKD).replace(Regex("\\p{M}+"),"")
        val points=cps(password)
        val alpha = (if(points.any { Character.isLowerCase(it) }) 26 else 0) + (if(points.any { Character.isUpperCase(it) }) 26 else 0) +
            (if(points.any { Character.isDigit(it) }) 10 else 0) + (if(points.any { !Character.isLetterOrDigit(it) }) 33 else 0)
        val normalized = p.replace('0','o').replace('1','i').replace('@','a').replace('3','e').replace('4','a').replace('5','s').replace('7','t')
        val noSuffix = p.trimEnd { it.isDigit() || !it.isLetter() }.replace('0','o').replace('1','i').replace('@','a').replace('3','e').replace('4','a').replace('5','s').replace('7','t')
        var bits = min(69.0, points.size * log2(max(2,alpha).toDouble()) * .58)
        var advice = "Use a unique, randomly generated password for each account."
        if(password.isBlank()){bits=min(bits,4.0);advice="Whitespace-only passwords are not recommended."}
        else if (p in common || normalized in common || noSuffix in common) {
            bits = min(bits, 9.0); advice = "This resembles a commonly used password."
        } else if (p.toSet().size == 1 || (2..p.length/2).any { period -> p.indices.all{i->p[i]==p[i%period]} }) {
            bits = min(bits, 14.0); advice = "Avoid repeated characters and patterns."
        } else if (keyboard.any { seq -> p.length >= 3 && (seq.contains(p) || seq.reversed().contains(p)) } ||
            keyboard.any { seq -> (0..max(0,p.length-4)).any { i -> p.length >= i+4 && (seq.contains(p.substring(i,i+4))||seq.reversed().contains(p.substring(i,i+4))) } }) {
            bits = min(bits, 17.0); advice = "Avoid predictable letter, number and keyboard sequences."
        } else if (Regex("^(19|20)[0-9]{2}$|^[0-9]{6,8}$|^\\d{1,4}[-./]\\d{1,2}[-./]\\d{1,4}$").matches(p)) {
            bits = min(bits, 17.0); advice = "Avoid birthdays, dates and short numeric passwords."
        } else if (noSuffix in words || normalized in words || p in words || comparison in words) {
            bits = min(bits, 20.0); advice = "A single dictionary word is easy to guess."
        } else if (p.split(Regex("[^a-z]+")).filter { it.isNotEmpty() }.let { it.size >= 2 && it.all(words::contains) }) {
            bits = min(bits, p.split(Regex("[^a-z]+")).filter { it.isNotEmpty() }.size * 8.0)
            advice = "Human-selected words may be predictable. Let the random generator choose them."
        } else if(dictionaryComponents(p,words)>=2||dictionaryComponents(noSuffix,words)>=2){
            bits=min(bits,dictEstimate(p,noSuffix,words));advice="This appears to combine predictable dictionary words."
        } else if(password.any{it.code>127}){
            bits=min(bits,54.0);advice="Manual assessment has limited confidence for mixed-script or uncommon characters. Prefer a unique random password."
        }
        if (knownBits != null && knownBits.isFinite() && knownBits >= 0) { bits = max(0.0,knownBits); advice = "Randomly generated; keep it unique and private." }
        val level = when { bits < 22 -> 1; bits < 36 -> 2; bits < 55 -> 3; bits < 75 -> 4; else -> 5 }
        fun duration(rate: Double,estimate:Double=bits): String {
            val seconds = 2.0.pow((estimate-1).coerceAtLeast(0.0)) / rate
            fun units(n:Long,u:String)="$n $u"+if(n==1L)"" else "s"
            return when {
                seconds < 1 -> "Under a second"
                seconds < 60 -> units(seconds.toLong(),"second")
                seconds < 3600 -> units((seconds/60).toLong(),"minute")
                seconds < 86400 -> units((seconds/3600).toLong(),"hour")
                seconds < 31_557_600 -> units((seconds/86400).toLong(),"day")
                seconds < 31_557_600 * 1_000_000 -> units((seconds/31_557_600).toLong(),"year")
                else -> "Over a million years"
            }
        }
        fun estimate(rate:Double):String{
            if(knownBits!=null&&knownBits.isFinite()&&knownBits>=0)return duration(rate)
            val lo=duration(rate,(bits-6).coerceAtLeast(0.0));val hi=duration(rate,bits+6)
            return if(lo==hi)lo else "$lo – $hi"
        }
        return Assessment(bits,level,listOf("","Very weak","Weak","Fair","Strong","Excellent")[level],advice,estimate(10.0),estimate(1e9))
    }
    private fun dictEstimate(p:String,base:String,words:Set<String>):Double=max(dictionaryComponents(p,words),dictionaryComponents(base,words)).coerceAtLeast(2)*8.0
}
