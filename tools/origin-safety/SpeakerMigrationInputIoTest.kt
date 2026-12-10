package com.example.chatbar.domain.card

import android.content.ContextWrapper
import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.CharacterCard
import com.example.chatbar.data.repository.CharacterRepository
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

/** Real Linux permission-denied input, not a fake storage/serializer exception.
 * This probes the actual Migration.run entry and preserves original file bytes. */
class SpeakerMigrationInputIoTest {
    @get:Rule val temp=TemporaryFolder()
    private val priorState="""{ "lastRunAt":7,"migratedCards":8,"skippedCards":9,"futureState":{"raw":4e+02} }"""
    private fun raw(id:String,duplicate:Boolean)="""{ "id":"$id","name":"Synthetic $id","createdAt":1,"updatedAt":1,"futureRoot":{"raw":1e+05},"characters":[{"id":"a","name":"Alice","futurePerson":"left"},{"id":"b","name":"${if(duplicate) "Alice" else "Bob"}","futurePerson":"right"}] }"""
    private inner class Fixture(healthyDuplicate:Boolean?=false) {
        val root=temp.newFolder()
        val context=object:ContextWrapper(null){override fun getFilesDir()=root}
        val storage=JsonFileStorage(context)
        val cards=CharacterRepository(storage)
        val folder=File(root,"entities/character_cards").apply{mkdirs()}
        val healthy=healthyDuplicate?.let{File(folder,"healthy.json").apply{writeText(raw("healthy",it))}}
        val blocked=File(folder,"blocked.json").apply{writeText(raw("blocked",true))}
        val state=File(root,"entities/character_speaker_migration_state.json")
        fun denyRead(block:()->Unit) {
            val path=blocked.toPath()
            check(Files.getFileStore(path).supportsFileAttributeView("posix")){"This controlled probe requires Linux POSIX permissions"}
            val saved=Files.getPosixFilePermissions(path)
            try {
                Files.setPosixFilePermissions(path,emptySet<PosixFilePermission>())
                assertThrows("Preflight: the actual input must reject a real filesystem read",IOException::class.java){blocked.inputStream().use{it.read()}}
                block()
            }finally{Files.setPosixFilePermissions(path,saved)}
        }
        fun expectedBlocked()=raw("blocked",true).replace("\"id\":\"b\",\"name\":\"Alice\"","\"id\":\"b\",\"name\":\"Alice (2)\"")
    }
    @Test fun coldReadFailurePropagatesWithoutPublishingMigrationSuccess():Unit=runBlocking {
        val f=Fixture();val bad=f.blocked.readBytes();val good=f.healthy!!.readBytes()
        f.denyRead {
            assertThrows(IOException::class.java){runBlocking{CharacterSpeakerMigration(f.storage,f.cards).run()}}
            assertFalse("Failed input enumeration must not publish a success marker",f.state.exists())
            assertTrue(f.cards.cachedCharacters.isEmpty())
        }
        assertArrayEquals(bad,f.blocked.readBytes());assertArrayEquals(good,f.healthy.readBytes())
    }
    @Test fun aPartialOrdinaryListCannotHideMigrationFailureAndSameRepositoryRetryFindsTheCard():Unit=runBlocking {
        val f=Fixture();val good=f.healthy!!.readBytes();val bad=f.blocked.readBytes()
        f.denyRead {
            // The normal list keeps its existing tolerant contract. Migration
            // must explicitly re-read a complete input despite initialized=true.
            assertEquals(listOf("healthy"),runBlocking{f.cards.getAll()}.map{it.id})
            val warm=f.cards.cachedCharacters
            assertThrows(IOException::class.java){runBlocking{CharacterSpeakerMigration(f.storage,f.cards).run()}}
            assertFalse(f.state.exists());assertEquals(warm,f.cards.cachedCharacters)
        }
        assertArrayEquals(bad,f.blocked.readBytes());assertArrayEquals(good,f.healthy.readBytes())
        CharacterSpeakerMigration(f.storage,f.cards).run()
        assertEquals(setOf("healthy","blocked"),f.cards.getAll().map{it.id}.toSet())
        assertEquals(f.expectedBlocked(),f.blocked.readText());assertArrayEquals(good,f.healthy.readBytes())
        assertTrue(f.state.isFile)
    }
    @Test fun warmReadFailureKeepsLastGoodRepositoryStorageCacheAndPriorState():Unit=runBlocking {
        val f=Fixture();f.cards.initialize();val warm=f.cards.getAll()
        val storageBefore=f.storage.observeAll("character_cards",CharacterCard.serializer()).first()
        val bad=f.blocked.readBytes();val good=f.healthy!!.readBytes();f.state.writeText(priorState)
        f.denyRead {
            assertThrows(IOException::class.java){runBlocking{CharacterSpeakerMigration(f.storage,f.cards).run()}}
            assertEquals(warm,f.cards.cachedCharacters)
            assertEquals(storageBefore,runBlocking{f.storage.observeAll("character_cards",CharacterCard.serializer()).first()})
            assertEquals(priorState,f.state.readText())
        }
        assertArrayEquals(bad,f.blocked.readBytes());assertArrayEquals(good,f.healthy.readBytes())
    }
    @Test fun unreadableOnlyCardMustNotBecomeAnEmptySuccessfulMigration():Unit=runBlocking {
        val f=Fixture(null);val bad=f.blocked.readBytes()
        f.denyRead {
            assertThrows(IOException::class.java){runBlocking{CharacterSpeakerMigration(f.storage,f.cards).run()}}
            assertFalse(f.state.exists())
        }
        assertArrayEquals(bad,f.blocked.readBytes())
        CharacterSpeakerMigration(f.storage,f.cards).run()
        assertEquals(f.expectedBlocked(),f.blocked.readText())
        assertEquals("blocked",f.cards.getAll().single().id)
    }
    @Test fun incompleteInitialInputDoesNotPartiallyMigrateTheHealthyDuplicate():Unit=runBlocking {
        val f=Fixture(true);val good=f.healthy!!.readBytes();val bad=f.blocked.readBytes();f.state.writeText(priorState)
        f.denyRead {
            assertThrows(IOException::class.java){runBlocking{CharacterSpeakerMigration(f.storage,f.cards).run()}}
            assertArrayEquals("No card should be normalized before complete initial input is available",good,f.healthy.readBytes())
            assertEquals(priorState,f.state.readText())
        }
        assertArrayEquals(bad,f.blocked.readBytes())
    }
}
