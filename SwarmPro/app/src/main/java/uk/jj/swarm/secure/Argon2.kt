// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.secure

/**
 * Argon2id (RFC 9106, version 1.3) with BLAKE2b (RFC 7693).
 * Kept in the app so the vault does not need a large crypto library. The same code as Torus File Manager's vault.
 * Checked against the RFC 9106 test vector and an independent implementation in the unit tests.
 */
object Argon2 {
    private const val BLOCK_WORDS=128
    private const val SYNC_POINTS=4
    private const val ADDRESSES_IN_BLOCK=128
    private const val VERSION=0x13
    private const val TYPE_ID=2

    data class Params(val memoryKb:Int,val iterations:Int,val parallelism:Int){
        init{require(parallelism in 1..16);require(iterations in 1..16);require(memoryKb>=8*parallelism&&memoryKb<=1_048_576)}
    }

    /** Derives [outLen] bytes from [password] and [salt]. */
    fun hash(password:ByteArray,salt:ByteArray,p:Params,outLen:Int=32,secret:ByteArray=ByteArray(0),ad:ByteArray=ByteArray(0)):ByteArray{
        require(salt.size>=8&&outLen>=4)
        val lanes=p.parallelism
        val memoryBlocks=(p.memoryKb/(SYNC_POINTS*lanes))*(SYNC_POINTS*lanes)
        val segmentLength=memoryBlocks/(lanes*SYNC_POINTS)
        val laneLength=segmentLength*SYNC_POINTS
        val h0=Blake2b(64).apply{
            int(lanes);int(outLen);int(p.memoryKb);int(p.iterations);int(VERSION);int(TYPE_ID)
            int(password.size);update(password);int(salt.size);update(salt);int(secret.size);update(secret);int(ad.size);update(ad)
        }.finish()
        val memory=LongArray(memoryBlocks*BLOCK_WORDS)
        try{
            val seed=ByteArray(72);System.arraycopy(h0,0,seed,0,64)
            for(lane in 0 until lanes)for(j in 0..1){
                le32(seed,64,j);le32(seed,68,lane)
                val block=hashLong(seed,1024);try{loadBlock(memory,(lane*laneLength+j)*BLOCK_WORDS,block)}finally{block.fill(0)}
            }
            seed.fill(0)
            val scratch=Scratch()
            for(pass in 0 until p.iterations)for(slice in 0 until SYNC_POINTS)for(lane in 0 until lanes)
                fillSegment(memory,scratch,pass,lane,slice,lanes,laneLength,segmentLength,memoryBlocks,p.iterations)
            scratch.clear()
            val last=LongArray(BLOCK_WORDS)
            for(lane in 0 until lanes){val off=(lane*laneLength+laneLength-1)*BLOCK_WORDS;for(i in 0 until BLOCK_WORDS)last[i]=last[i] xor memory[off+i]}
            val bytes=ByteArray(1024);for(i in 0 until BLOCK_WORDS)le64(bytes,i*8,last[i]);last.fill(0)
            return try{hashLong(bytes,outLen)}finally{bytes.fill(0)}
        }finally{memory.fill(0);h0.fill(0)}
    }

    private class Scratch{
        val r=LongArray(BLOCK_WORDS);val z=LongArray(BLOCK_WORDS)
        val zero=LongArray(BLOCK_WORDS);val input=LongArray(BLOCK_WORDS);val address=LongArray(BLOCK_WORDS)
        fun clear(){r.fill(0);z.fill(0);input.fill(0);address.fill(0)}
    }

    private fun fillSegment(m:LongArray,s:Scratch,pass:Int,lane:Int,slice:Int,lanes:Int,laneLength:Int,segmentLength:Int,total:Int,passes:Int){
        val independent=pass==0&&slice<SYNC_POINTS/2
        if(independent){s.input.fill(0);s.input[0]=pass.toLong();s.input[1]=lane.toLong();s.input[2]=slice.toLong();s.input[3]=total.toLong();s.input[4]=passes.toLong();s.input[5]=TYPE_ID.toLong()}
        var start=0
        if(pass==0&&slice==0){start=2;if(independent)nextAddresses(s)}
        var curr=lane*laneLength+slice*segmentLength+start
        var prev=if(curr%laneLength==0)curr+laneLength-1 else curr-1
        for(i in start until segmentLength){
            if(curr%laneLength==1)prev=curr-1
            val rand:Long=if(independent){if(i%ADDRESSES_IN_BLOCK==0)nextAddresses(s);s.address[i%ADDRESSES_IN_BLOCK]}else m[prev*BLOCK_WORDS]
            var refLane=((rand ushr 32)%lanes).toInt()
            if(pass==0&&slice==0)refLane=lane
            val refIndex=indexAlpha(pass,slice,i,segmentLength,laneLength,rand and 0xFFFFFFFFL,refLane==lane)
            compress(m,prev*BLOCK_WORDS,m,(refLane*laneLength+refIndex)*BLOCK_WORDS,m,curr*BLOCK_WORDS,pass!=0,s)
            curr++;prev++
        }
    }

    private fun indexAlpha(pass:Int,slice:Int,index:Int,segmentLength:Int,laneLength:Int,j1:Long,sameLane:Boolean):Int{
        val area:Long=if(pass==0){
            if(slice==0)(index-1).toLong()
            else if(sameLane)(slice*segmentLength+index-1).toLong()
            else (slice*segmentLength+if(index==0)-1 else 0).toLong()
        }else{
            if(sameLane)(laneLength-segmentLength+index-1).toLong()
            else (laneLength-segmentLength+if(index==0)-1 else 0).toLong()
        }
        var rel=(j1*j1) ushr 32
        rel=area-1-((area*rel) ushr 32)
        val startPos=if(pass!=0&&slice!=SYNC_POINTS-1)((slice+1)*segmentLength).toLong() else 0L
        return ((startPos+rel)%laneLength).toInt()
    }

    private fun nextAddresses(s:Scratch){
        s.input[6]++
        compress(s.zero,0,s.input,0,s.address,0,false,s)
        compress(s.zero,0,s.address,0,s.address,0,false,s)
    }

    /** G: dst = P(x xor y) xor (x xor y), xor-ed into dst when [withXor]. Inputs may alias dst. */
    private fun compress(x:LongArray,xo:Int,y:LongArray,yo:Int,dst:LongArray,dOff:Int,withXor:Boolean,s:Scratch){
        val r=s.r;val z=s.z
        for(i in 0 until BLOCK_WORDS){r[i]=x[xo+i] xor y[yo+i]}
        System.arraycopy(r,0,z,0,BLOCK_WORDS)
        for(row in 0 until 8){val b=row*16
            round(z,b,b+1,b+2,b+3,b+4,b+5,b+6,b+7,b+8,b+9,b+10,b+11,b+12,b+13,b+14,b+15)}
        for(col in 0 until 8){val b=col*2
            round(z,b,b+1,b+16,b+17,b+32,b+33,b+48,b+49,b+64,b+65,b+80,b+81,b+96,b+97,b+112,b+113)}
        if(withXor)for(i in 0 until BLOCK_WORDS)dst[dOff+i]=dst[dOff+i] xor z[i] xor r[i]
        else for(i in 0 until BLOCK_WORDS)dst[dOff+i]=z[i] xor r[i]
    }

    private fun round(v:LongArray,i0:Int,i1:Int,i2:Int,i3:Int,i4:Int,i5:Int,i6:Int,i7:Int,i8:Int,i9:Int,i10:Int,i11:Int,i12:Int,i13:Int,i14:Int,i15:Int){
        gb(v,i0,i4,i8,i12);gb(v,i1,i5,i9,i13);gb(v,i2,i6,i10,i14);gb(v,i3,i7,i11,i15)
        gb(v,i0,i5,i10,i15);gb(v,i1,i6,i11,i12);gb(v,i2,i7,i8,i13);gb(v,i3,i4,i9,i14)
    }

    private fun fBlaMka(x:Long,y:Long):Long=x+y+2*((x and 0xFFFFFFFFL)*(y and 0xFFFFFFFFL))

    private fun gb(v:LongArray,a:Int,b:Int,c:Int,d:Int){
        var va=v[a];var vb=v[b];var vc=v[c];var vd=v[d]
        va=fBlaMka(va,vb);vd=java.lang.Long.rotateRight(vd xor va,32)
        vc=fBlaMka(vc,vd);vb=java.lang.Long.rotateRight(vb xor vc,24)
        va=fBlaMka(va,vb);vd=java.lang.Long.rotateRight(vd xor va,16)
        vc=fBlaMka(vc,vd);vb=java.lang.Long.rotateRight(vb xor vc,63)
        v[a]=va;v[b]=vb;v[c]=vc;v[d]=vd
    }

    /** H' — the variable-length hash built on BLAKE2b. */
    private fun hashLong(input:ByteArray,outLen:Int):ByteArray{
        val out=ByteArray(outLen)
        if(outLen<=64){val h=Blake2b(outLen).apply{int(outLen);update(input)}.finish();System.arraycopy(h,0,out,0,outLen);return out}
        var v=Blake2b(64).apply{int(outLen);update(input)}.finish()
        System.arraycopy(v,0,out,0,32);var pos=32
        val r=(outLen+31)/32-2
        for(i in 2..r){val next=Blake2b(64).apply{update(v)}.finish();v.fill(0);v=next;System.arraycopy(v,0,out,pos,32);pos+=32}
        val tail=outLen-32*r
        val last=Blake2b(tail).apply{update(v)}.finish();System.arraycopy(last,0,out,pos,tail);v.fill(0);last.fill(0)
        return out
    }

    private fun loadBlock(m:LongArray,off:Int,b:ByteArray){for(i in 0 until BLOCK_WORDS)m[off+i]=rd64(b,i*8)}
    private fun le32(b:ByteArray,off:Int,v:Int){b[off]=v.toByte();b[off+1]=(v ushr 8).toByte();b[off+2]=(v ushr 16).toByte();b[off+3]=(v ushr 24).toByte()}
    private fun le64(b:ByteArray,off:Int,v:Long){for(i in 0..7)b[off+i]=(v ushr (8*i)).toByte()}
    private fun rd64(b:ByteArray,off:Int):Long{var v=0L;for(i in 7 downTo 0)v=(v shl 8) or (b[off+i].toLong() and 0xFF);return v}

    /** BLAKE2b (RFC 7693), unkeyed. */
    internal class Blake2b(private val outLen:Int){
        private val h=LongArray(8);private val buf=ByteArray(128);private var bufLen=0;private var t0=0L;private var t1=0L;private val m=LongArray(16);private val v=LongArray(16)
        init{require(outLen in 1..64);for(i in 0..7)h[i]=IV[i];h[0]=h[0] xor (0x01010000L or outLen.toLong())}
        fun int(x:Int){val b=ByteArray(4);le32(b,0,x);update(b)}
        fun update(data:ByteArray){var off=0;var len=data.size
            while(len>0){if(bufLen==128){inc(128);compress(false);bufLen=0}
                val n=minOf(128-bufLen,len);System.arraycopy(data,off,buf,bufLen,n);bufLen+=n;off+=n;len-=n}}
        fun finish():ByteArray{inc(bufLen.toLong());for(i in bufLen until 128)buf[i]=0;compress(true)
            val full=ByteArray(64);for(i in 0..7)le64(full,i*8,h[i])
            val out=full.copyOf(outLen);full.fill(0);buf.fill(0);h.fill(0);m.fill(0);v.fill(0);return out}
        private fun inc(n:Long){val before=t0;t0+=n;if(java.lang.Long.compareUnsigned(t0,before)<0)t1++}
        private fun compress(last:Boolean){
            for(i in 0..15)m[i]=rd64(buf,i*8)
            for(i in 0..7){v[i]=h[i];v[i+8]=IV[i]}
            v[12]=v[12] xor t0;v[13]=v[13] xor t1;if(last)v[14]=v[14].inv()
            for(r in 0 until 12){val s=SIGMA[r%10]
                g(0,4,8,12,m[s[0]],m[s[1]]);g(1,5,9,13,m[s[2]],m[s[3]]);g(2,6,10,14,m[s[4]],m[s[5]]);g(3,7,11,15,m[s[6]],m[s[7]])
                g(0,5,10,15,m[s[8]],m[s[9]]);g(1,6,11,12,m[s[10]],m[s[11]]);g(2,7,8,13,m[s[12]],m[s[13]]);g(3,4,9,14,m[s[14]],m[s[15]])}
            for(i in 0..7)h[i]=h[i] xor v[i] xor v[i+8]
        }
        private fun g(a:Int,b:Int,c:Int,d:Int,x:Long,y:Long){
            v[a]=v[a]+v[b]+x;v[d]=java.lang.Long.rotateRight(v[d] xor v[a],32)
            v[c]=v[c]+v[d];v[b]=java.lang.Long.rotateRight(v[b] xor v[c],24)
            v[a]=v[a]+v[b]+y;v[d]=java.lang.Long.rotateRight(v[d] xor v[a],16)
            v[c]=v[c]+v[d];v[b]=java.lang.Long.rotateRight(v[b] xor v[c],63)
        }
        companion object{
            private val IV=longArrayOf(0x6a09e667f3bcc908L,-0x4498517a7b3558c5L,0x3c6ef372fe94f82bL,-0x5ab00ac5a0e2c90fL,0x510e527fade682d1L,-0x64fa9773d4c193e1L,0x1f83d9abfb41bd6bL,0x5be0cd19137e2179L)
            private val SIGMA=arrayOf(
                intArrayOf(0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15),intArrayOf(14,10,4,8,9,15,13,6,1,12,0,2,11,7,5,3),
                intArrayOf(11,8,12,0,5,2,15,13,10,14,3,6,7,1,9,4),intArrayOf(7,9,3,1,13,12,11,14,2,6,5,10,4,0,15,8),
                intArrayOf(9,0,5,7,2,4,10,15,14,1,11,12,6,8,3,13),intArrayOf(2,12,6,10,0,11,8,3,4,13,7,5,15,14,1,9),
                intArrayOf(12,5,1,15,14,13,4,10,0,7,6,3,9,2,8,11),intArrayOf(13,11,7,14,12,1,3,9,5,0,15,4,8,6,2,10),
                intArrayOf(6,15,14,9,11,3,0,8,12,2,13,7,1,4,10,5),intArrayOf(10,2,8,4,7,6,1,5,15,11,9,14,3,12,13,0))
        }
    }
}
