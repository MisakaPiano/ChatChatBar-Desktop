package com.example.chatbar.data.local

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** In-memory capability for a private, immutable raw editor snapshot. It is not
 * a persisted entity/transport field and never accepts a caller-provided path. */
internal class RetainedEntitySource private constructor(
    private val owner: Owner,
    private val domain: File,
    private val original: EntityEditSource,
    private val snapshot: File,
    private val channel: FileChannel,
    private val liveLock: FileLock
) {
    private val monitor=Any()
    private var retired=false
    private var readers=0
    private var disposed=false

    private fun requireIdentity(source:EntityEditSource, root:File) {
        if(root.canonicalFile!=domain || source.entityType!=original.entityType ||
            source.id!=original.id || source.rawSha256!=original.rawSha256 ||
            source.payloadField!=null || source.retained!==this)
            throw IOException("Retained editor source does not match its declared identity")
        if(Files.isSymbolicLink(snapshot.toPath()) || snapshot.canonicalFile!=snapshot.absoluteFile ||
            !snapshot.isFile) throw IOException("Retained editor source is no longer readable")
    }

    fun pin(source:EntityEditSource, root:File):Pin = synchronized(monitor) {
        requireIdentity(source,root)
        if(retired)throw IOException("Retained editor source has been released")
        readers++
        Pin()
    }

    inner class Pin internal constructor():AutoCloseable {
        private var closed=false
        fun file(source:EntityEditSource,root:File):File = synchronized(monitor) {
            if(closed)throw IOException("Retained editor read has ended")
            // A pin admitted before retirement remains usable until this one
            // locked representation operation ends; no new reader is admitted.
            requireIdentity(source,root)
            snapshot
        }
        override fun close() = synchronized(monitor) {
            if(!closed){closed=true;check(readers>0);readers--;deleteIfUnused()}
        }
    }

    internal fun release() { owner.release(this) }

    internal fun retire() = synchronized(monitor) { retired=true;deleteIfUnused() }

    private fun deleteIfUnused() {
        if(!retired || readers!=0 || disposed)return
        disposed=true
        // Cleanup cannot turn an already committed user save into a failure.
        // If unlink fails, the next capture can retry this unlocked orphan.
        runCatching{liveLock.release()};runCatching{channel.close()}
        runCatching{snapshot.delete()}
    }

    internal class Owner(
        private val domainRoot:File,
        private val noBackupRoot:File,
        private val entityType:String
    ):AutoCloseable {
        private val monitor=Any()
        private var closed=false
        private val sources=linkedSetOf<RetainedEntitySource>()

        init { require(entityType in setOf("world_books", "character_cards")) }
        private val prefix get() = if (entityType == "world_books") "worldbook-v1-" else "character-v1-"

        fun keepOnly(source:RetainedEntitySource?) {
            val release=synchronized(monitor) {
                sources.filter{it!==source}.also{sources.removeAll(it.toSet())}
            }
            release.forEach{it.retire()}
        }

        fun release(source:RetainedEntitySource) {
            val removed=synchronized(monitor){sources.remove(source)}
            if(removed)source.retire()
        }

        override fun close() {
            val release=synchronized(monitor) {
                closed=true;sources.toList().also{sources.clear()}
            }
            release.forEach{it.retire()}
        }

        fun requireStorage(root:File, type:String) {
            if(root.canonicalFile!=domainRoot.canonicalFile || type!=entityType)
                throw IOException("Editor source owner belongs to another data root or entity type")
            synchronized(monitor){if(closed)throw IOException("Editor source owner has ended")}
        }

        fun capture(file:File, source:EntityEditSource,checkActive:()->Unit):RetainedEntitySource {
            require(source.entityType==entityType && source.payloadField==null && source.retained==null)
            checkActive()
            synchronized(monitor){if(closed)throw IOException("Editor source owner has ended")}
            val domain=domainRoot.canonicalFile
            // All admitted input/staged bytes belong to this owner's collection.
            // Refuse before creating a snapshot or touching orphan cleanup.
            val collection=File(domain,"entities/$entityType").canonicalFile.toPath()
            val input=file.canonicalFile.toPath()
            if(!collection.startsWith(domain.toPath()) || input==collection || !input.startsWith(collection))
                throw IOException("Editor source bytes belong to another data root")
            val noBackup=noBackupRoot.canonicalFile
            val root=File(noBackup,DIRECTORY)
            if(Files.isSymbolicLink(root.toPath()) ||
                (!root.isDirectory && !root.mkdirs()) || root.canonicalFile!=root.absoluteFile)
                throw IOException("Cannot prepare private editor source storage")
            return withRegistry(root) {
                cleanupOrphans(root)
                checkActive()
                val snapshot=File(root,"$prefix${UUID.randomUUID()}.raw")
                var output:FileChannel?=null;var lock:FileLock?=null;var registered=false
                try {
                    val destination=FileChannel.open(snapshot.toPath(),StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.READ,StandardOpenOption.WRITE)
                    output=destination
                    val capturedLock=destination.lock()
                    lock=capturedLock
                    val digest=MessageDigest.getInstance("SHA-256")
                    file.inputStream().buffered().use{input->
                        val bytes=ByteArray(65536)
                        while(true){
                            checkActive();val count=input.read(bytes);if(count<0)break
                            digest.update(bytes,0,count)
                            val buffer=ByteBuffer.wrap(bytes,0,count)
                            while(buffer.hasRemaining()){checkActive();destination.write(buffer)}
                        }
                    }
                    val hash=digest.digest().joinToString(""){"%02x".format(it)}
                    if(hash!=source.rawSha256)throw IOException("Editor source changed while retaining its original bytes")
                    checkActive()
                    val retained=RetainedEntitySource(this,domain,source,snapshot,destination,capturedLock)
                    synchronized(monitor){
                        if(closed)throw IOException("Editor source owner has ended")
                        sources.add(retained);registered=true
                    }
                    retained
                } finally {
                    if(!registered){runCatching{lock?.release()};runCatching{output?.close()};runCatching{snapshot.delete()}}
                }
            }
        }
    }

    companion object {
        private const val DIRECTORY="editor-origins-v1"
        private const val PREFIX="worldbook-v1-"
        private val ownedName=Regex("(?:worldbook|character)-v1-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.raw")
        private val registryGuards=ConcurrentHashMap<String,Any>()

        private fun <T> withRegistry(root:File,action:()->T):T {
            val registry=File(root,".registry.lock")
            if(Files.isSymbolicLink(registry.toPath()) || (registry.exists()&&!registry.isFile))
                throw IOException("Invalid editor source registry")
            // The JVM guard avoids overlapping locks in this process. The real
            // file lock also protects capture/cleanup against another process.
            return synchronized(registryGuards.getOrPut(root.path){Any()}) {
                FileChannel.open(registry.toPath(),StandardOpenOption.CREATE,StandardOpenOption.WRITE).use{channel->
                    channel.lock().use{action()}
                }
            }
        }

        private fun cleanupOrphans(root:File) {
            val files=root.listFiles()?:throw IOException("Cannot inspect private editor sources")
            for(file in files){
                if(!ownedName.matches(file.name) || Files.isSymbolicLink(file.toPath()) ||
                    !Files.isRegularFile(file.toPath(),LinkOption.NOFOLLOW_LINKS))continue
                // A live owner holds this exact snapshot lock. Never retire a
                // live editor merely because another storage instance started.
                try {
                    var orphan=false
                    FileChannel.open(file.toPath(),StandardOpenOption.READ,StandardOpenOption.WRITE).use{channel->
                        val lock=try{channel.tryLock()}catch(_:OverlappingFileLockException){null}
                        if(lock!=null){lock.release();orphan=true}
                    }
                    if(orphan)file.delete()
                }catch(_:IOException){/* Leave uncertain files and retry later. */}
            }
        }
    }
}
