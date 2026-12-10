package com.example.chatbar.domain.card

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import com.example.chatbar.ChatBarApp
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.CharacterCard
import com.example.chatbar.data.repository.CharacterRepository
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28],application=Application::class)
class SpeakerMigrationRawIntegrationTest {
    @get:Rule val temp=TemporaryFolder()
    private val raw="""{ "id":"card", "name":"Synthetic", "createdAt":1, "updatedAt":9,"futureRoot":{"raw":1e+05},"characters":[{"id":"a","name":"Alice","futurePerson":"left"},{"id":"b","name":"Alice","futurePerson":"right"}] }"""
    private inner class Fixture {
        val root=temp.newFolder()
        val context=object:ContextWrapper(null){override fun getFilesDir()=root}
        val storage=JsonFileStorage(context)
        val cards=CharacterRepository(storage)
        val file=File(root,"entities/character_cards/card.json").apply{parentFile!!.mkdirs();writeText(raw)}
    }
    @Test fun actualMigrationPublicationPrecedesCancellationAndKeepsTheWarmProjection():Unit=runBlocking {
        val f=Fixture();f.cards.initialize();val original=f.cards.getAll().single()
        var observed=false;var atBoundary:CharacterCard?=null
        val migration=launch(start=CoroutineStart.LAZY){CharacterSpeakerMigration(f.storage,f.cards).run()}
        val observer=launch(Dispatchers.Unconfined){
            f.storage.observeAll("character_cards",CharacterCard.serializer()).collect{items->
                if(!observed&&items.any{it.characters.map{p->p.name}==listOf("Alice","Alice (2)")}){
                    observed=true;atBoundary=f.cards.cachedCharacters.single();migration.cancel()
                }
            }
        }
        try{migration.start();withTimeout(15_000){migration.join()}}finally{observer.cancelAndJoin()}
        assertTrue(observed);assertTrue(migration.isCancelled)
        val planned=original.copy(characters=CharacterSpeakerNamePolicy.normalizeUnique(original.characters))
        assertEquals("Warm projection must already reflect the committed raw migration",planned,atBoundary)
        assertEquals(planned,f.cards.getAll().single())
        assertEquals(planned,CharacterRepository(JsonFileStorage(f.context)).getAll().single())
        assertEquals(raw.replace("\"id\":\"b\",\"name\":\"Alice\"","\"id\":\"b\",\"name\":\"Alice (2)\""),f.file.readText())
        assertFalse(File(f.root,"entities/character_speaker_migration_state.json").exists())
    }
    @Test fun cancelledMigrationWhileQueuedDoesNotRewriteOrPublishSuccess():Unit=runBlocking {
        val f=Fixture();f.cards.initialize();val before=f.file.readBytes();val warm=f.cards.getAll()
        @Suppress("UNCHECKED_CAST")
        val mutexes=JsonFileStorage::class.java.getDeclaredField("entityMutexes").apply{isAccessible=true}.get(f.storage) as ConcurrentHashMap<String,Mutex>
        val real=mutexes.getValue("character_cards");real.lock();var held=true
        val queued=CompletableDeferred<Unit>()
        mutexes["character_cards"]=object:Mutex by real {
            override suspend fun lock(owner:Any?){queued.complete(Unit);real.lock(owner)}
        }
        val migration=launch(Dispatchers.Default){CharacterSpeakerMigration(f.storage,f.cards).run()}
        try{
            withTimeout(15_000){queued.await()};migration.cancel();real.unlock();held=false
            withTimeout(15_000){migration.join()}
            assertTrue(migration.isCancelled);assertArrayEquals(before,f.file.readBytes())
            assertEquals(warm,f.cards.getAll())
            assertFalse(File(f.root,"entities/character_speaker_migration_state.json").exists())
        }finally{if(held)real.unlock();mutexes["character_cards"]=real;migration.cancelAndJoin()}
    }
    @Test fun actualPersistentStartupSequencePassesRepeatedCharacterIdsWithoutLosingRawData():Unit=runBlocking {
        val app=ChatBarApp()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext",Context::class.java).apply{isAccessible=true}.invoke(app,RuntimeEnvironment.getApplication())
        ChatBarApp::class.java.getDeclaredField("instance").apply{isAccessible=true}.set(null,app)
        val file=File(app.filesDir,"entities/character_cards/card.json").apply{parentFile!!.mkdirs();writeText(raw.replace("\"id\":\"b\"","\"id\":\"a\""))}
        val before=file.readText()
        // Cancel only incidental applicationScope launches. Invoke the real
        // persistent initialization sequence synchronously, not a fake migration.
        app.applicationScope.cancel()
        try {
            ChatBarApp::class.java.getDeclaredMethod("initializeDependencies").apply{isAccessible=true}.invoke(app)
            suspendCoroutineUninterceptedOrReturn<Unit>{ continuation ->
                try {
                    ChatBarApp::class.java.getDeclaredMethod("initializePersistentStateLocked",kotlin.coroutines.Continuation::class.java)
                        .apply{isAccessible=true}.invoke(app,continuation)
                }catch(error:InvocationTargetException){throw error.targetException}
            }
            assertEquals(before.replace("\"id\":\"a\",\"name\":\"Alice\",\"futurePerson\":\"right\"","\"id\":\"a\",\"name\":\"Alice (2)\",\"futurePerson\":\"right\""),file.readText())
            assertEquals(listOf("Alice","Alice (2)"),app.characterRepository.getById("card")!!.characters.map{it.name})
            assertTrue(File(app.filesDir,"entities/character_speaker_migration_state.json").isFile)
        }finally{app.applicationScope.cancel();runCatching{app.voicePlaybackController.stop()}}
    }
}
