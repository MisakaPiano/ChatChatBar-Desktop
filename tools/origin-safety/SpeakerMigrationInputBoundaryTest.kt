package com.example.chatbar.domain.card

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.CharacterCard
import com.example.chatbar.data.repository.CharacterRepository
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

/** Additional actual filesystem/lock boundaries requested by source review.
 * Synthetic Linux host only, no fake writer or reconstructed user data. */
class SpeakerMigrationInputBoundaryTest {
    @get:Rule val temp=TemporaryFolder()
    private val prior="""{ "lastRunAt":7,"migratedCards":8,"skippedCards":9,"futureState":{"raw":4e+02} }"""
    private fun raw(id:String,duplicate:Boolean,time:Int=1)="""{ "id":"$id","name":"Synthetic $id","createdAt":1,"updatedAt":$time,"futureRoot":{"raw":1e+05},"characters":[{"id":"a","name":"Alice","futurePerson":"left"},{"id":"b","name":"${if(duplicate) "Alice" else "Bob"}","futurePerson":"right"}] }"""
    private fun normalized(text:String)=text.replace("\"id\":\"b\",\"name\":\"Alice\"","\"id\":\"b\",\"name\":\"Alice (2)\"")
    private inner class Fixture(val healthyDuplicate:Boolean=false) {
        val root=temp.newFolder()
        val context=object:ContextWrapper(null){override fun getFilesDir()=root}
        val storage=JsonFileStorage(context);val cards=CharacterRepository(storage)
        val folder=File(root,"entities/character_cards").apply{mkdirs()}
        val healthy=File(folder,"healthy.json").apply{writeText(raw("healthy",healthyDuplicate,30))}
        val blocked=File(folder,"blocked.json").apply{writeText(raw("blocked",true,10))}
        val state=File(root,"entities/character_speaker_migration_state.json").apply{writeText(prior)}
        fun deny(path:File,action:()->Unit) {
            check(Files.getFileStore(path.toPath()).supportsFileAttributeView("posix"))
            val saved=Files.getPosixFilePermissions(path.toPath())
            try{Files.setPosixFilePermissions(path.toPath(),emptySet<PosixFilePermission>());action()}
            finally{Files.setPosixFilePermissions(path.toPath(),saved)}
        }
    }
    @Test fun aLegitimateEmptyDirectorySucceedsAndKeepsAnEmptyProjection():Unit=runBlocking {
        val f=Fixture();assertTrue(f.healthy.delete());assertTrue(f.blocked.delete());assertTrue(f.state.delete())
        CharacterSpeakerMigration(f.storage,f.cards).run()
        assertTrue(f.cards.getAll().isEmpty());assertTrue(f.folder.listFiles()!!.isEmpty())
        val state=f.storage.json.parseToJsonElement(f.state.readText()).toString()
        assertTrue(state.contains("\"migratedCards\":0"));assertTrue(state.contains("\"skippedCards\":0"))
    }
    @Test fun unreadableDirectoryFailsWithoutReplacingLastGoodSnapshotsAndCanRetry():Unit=runBlocking {
        val f=Fixture();f.cards.initialize();val warm=f.cards.getAll()
        val cached=f.storage.observeAll("character_cards",CharacterCard.serializer()).first()
        val first=f.healthy.readBytes();val second=f.blocked.readBytes()
        f.deny(f.folder) {
            assertThrows(IOException::class.java){Files.newDirectoryStream(f.folder.toPath()).use{it.iterator().hasNext()}}
            assertNull("Actual directory enumeration must fail",f.folder.listFiles())
            assertThrows(IOException::class.java){runBlocking{CharacterSpeakerMigration(f.storage,f.cards).run()}}
            assertEquals(warm,f.cards.cachedCharacters)
            assertEquals(cached,runBlocking{f.storage.observeAll("character_cards",CharacterCard.serializer()).first()})
            assertEquals(prior,f.state.readText())
        }
        assertArrayEquals(first,f.healthy.readBytes());assertArrayEquals(second,f.blocked.readBytes())
        CharacterSpeakerMigration(f.storage,f.cards).run()
        assertArrayEquals(first,f.healthy.readBytes());assertEquals(normalized(raw("blocked",true,10)),f.blocked.readText())
    }
    @Test fun aLaterInputReadFailureDoesNotPublishTheAlreadyDecodedNewerHealthyRow():Unit=runBlocking {
        val f=Fixture();f.cards.initialize();val warm=f.cards.getAll()
        val cached=f.storage.observeAll("character_cards",CharacterCard.serializer()).first()
        // File.listFiles has no promised filename order. Use the actual first
        // readable input and actual last denied input without replacing storage.
        val ordered=f.folder.listFiles{v->v.extension=="json"}!!.toList();assertEquals(2,ordered.size)
        val healthy=ordered.first();val blocked=ordered.last()
        val value=f.storage.json.decodeFromString(CharacterCard.serializer(),healthy.readText())
        val newer=healthy.readText().replace("\"name\":\"Synthetic ${value.id}\"","\"name\":\"New physical title\"")
        healthy.writeText(newer);val blockedText=blocked.readText();val blockedBytes=blocked.readBytes()
        assertEquals(ordered.map{it.name},f.folder.listFiles{v->v.extension=="json"}!!.map{it.name})
        f.deny(blocked) {
            assertThrows(IOException::class.java){blocked.inputStream().use{it.read()}}
            val error=assertThrows(IOException::class.java){runBlocking{CharacterSpeakerMigration(f.storage,f.cards).run()}}
            assertTrue(generateSequence<Throwable>(error){it.cause}.any{it.message.orEmpty().contains(blocked.name)})
            assertEquals(warm,f.cards.cachedCharacters)
            assertEquals(cached,runBlocking{f.storage.observeAll("character_cards",CharacterCard.serializer()).first()})
            assertEquals(prior,f.state.readText());assertEquals(newer,healthy.readText())
        }
        assertArrayEquals(blockedBytes,blocked.readBytes())
        CharacterSpeakerMigration(f.storage,f.cards).run()
        assertEquals(normalized(newer),healthy.readText());assertEquals(normalized(blockedText),blocked.readText())
        assertEquals("New physical title",f.cards.getAll().first{it.id==value.id}.name)
    }
    @Test fun aCommittedFirstCardSurvivesFollowingRefreshFailureAndRetryContinues():Unit=runBlocking {
        val f=Fixture(true);f.cards.initialize();assertEquals(listOf("healthy","blocked"),f.cards.getAll().map{it.id})
        val first=f.healthy.readText();val second=f.blocked.readBytes()
        val permissions=Files.getPosixFilePermissions(f.blocked.toPath())
        var observed=false;var boundary:List<CharacterCard>?=null
        val observer=launch(Dispatchers.Unconfined){f.storage.observeAll("character_cards",CharacterCard.serializer()).collect{items->
            if(!observed&&items.any{it.id=="healthy"&&it.characters.map{p->p.name}==listOf("Alice","Alice (2)")}){
                observed=true;boundary=f.cards.cachedCharacters
                assertEquals(normalized(first),f.healthy.readText())
                Files.setPosixFilePermissions(f.blocked.toPath(),emptySet<PosixFilePermission>())
                assertThrows(IOException::class.java){f.blocked.inputStream().use{it.read()}}
            }
        }}
        try{
            assertThrows(IOException::class.java){runBlocking{CharacterSpeakerMigration(f.storage,f.cards).run()}}
            assertTrue(observed);assertEquals(normalized(first),f.healthy.readText())
            assertEquals(boundary,f.cards.cachedCharacters)
            assertEquals(boundary!!.associateBy{it.id},f.storage.observeAll("character_cards",CharacterCard.serializer()).first().associateBy{it.id})
            assertEquals(listOf("Alice","Alice (2)"),f.cards.cachedCharacters.first{it.id=="healthy"}.characters.map{it.name})
            assertEquals(listOf("Alice","Alice"),f.cards.cachedCharacters.first{it.id=="blocked"}.characters.map{it.name})
            assertEquals(prior,f.state.readText())
        }finally{observer.cancelAndJoin();Files.setPosixFilePermissions(f.blocked.toPath(),permissions)}
        assertArrayEquals(second,f.blocked.readBytes())
        val committed=f.healthy.readBytes()
        CharacterSpeakerMigration(f.storage,f.cards).run()
        assertArrayEquals(committed,f.healthy.readBytes());assertEquals(normalized(raw("blocked",true,10)),f.blocked.readText())
        val finished=f.folder.listFiles()!!.associate{it.name to it.readBytes().toList()}
        CharacterSpeakerMigration(f.storage,f.cards).run()
        assertEquals(finished,f.folder.listFiles()!!.associate{it.name to it.readBytes().toList()})
        assertEquals(f.cards.getAll(),CharacterRepository(JsonFileStorage(f.context)).getAll())
    }
    @Test fun cancellationAfterCompleteInputBeforeRewriteAdmissionLeavesAllRowsAndState():Unit=runBlocking {
        val f=Fixture(true);f.cards.initialize();val warm=f.cards.getAll()
        val before=f.folder.listFiles()!!.associate{it.name to it.readBytes().toList()}
        @Suppress("UNCHECKED_CAST")
        val mutexes=JsonFileStorage::class.java.getDeclaredField("entityMutexes").apply{isAccessible=true}.get(f.storage) as ConcurrentHashMap<String,Mutex>
        val real=mutexes.getValue("character_cards");val reached=CompletableDeferred<Unit>();val resume=CompletableDeferred<Unit>()
        mutexes["character_cards"]=object:Mutex by real {
            override suspend fun lock(owner:Any?){
                if(!reached.isCompleted&&Thread.currentThread().stackTrace.any{it.methodName.contains("rewriteEntityIfUnchanged")}){reached.complete(Unit);resume.await()}
                real.lock(owner)
            }
        }
        val migration=launch(Dispatchers.Default){CharacterSpeakerMigration(f.storage,f.cards).run()}
        try{
            withTimeout(15_000){reached.await()};migration.cancel();resume.complete(Unit)
            withTimeout(15_000){migration.join()};assertTrue(migration.isCancelled)
            assertEquals(before,f.folder.listFiles()!!.associate{it.name to it.readBytes().toList()})
            assertEquals(prior,f.state.readText());assertEquals(warm,f.cards.cachedCharacters)
        }finally{resume.complete(Unit);migration.cancelAndJoin();mutexes["character_cards"]=real}
        CharacterSpeakerMigration(f.storage,f.cards).run()
        assertEquals(normalized(raw("healthy",true,30)),f.healthy.readText())
        assertEquals(normalized(raw("blocked",true,10)),f.blocked.readText())
    }
}
