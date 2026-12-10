package com.example.chatbar.desktop

import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.*
import com.example.chatbar.domain.lanSync.*
import com.example.chatbar.domain.syncStore.*
import com.sun.nio.file.ExtendedOpenOption.NOSHARE_READ
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlin.test.*

/** Actual signed incoming Node/Dependencies/desktop-validator boundary, synthetic private roots. */
class DesktopAvifDependencyBoundaryTest {
    private val still = Base64.getDecoder().decode("AAAAIGZ0eXBhdmlmAAAAAGF2aWZtaWYxbWlhZk1BMUEAAADybWV0YQAAAAAAAAAoaGRscgAAAAAAAAAAcGljdAAAAAAAAAAAAAAAAGxpYmF2aWYAAAAADnBpdG0AAAAAAAEAAAAeaWxvYwAAAABEAAABAAEAAAABAAABGgAAABcAAAAoaWluZgAAAAAAAQAAABppbmZlAgAAAAABAABhdjAxQ29sb3IAAAAAamlwcnAAAABLaXBjbwAAABRpc3BlAAAAAAAAAAEAAAABAAAAEHBpeGkAAAAAAwgICAAAAAxhdjFDgSAAAAAAABNjb2xybmNseAABAA0ABoAAAAAXaXBtYQAAAAAAAAABAAEEAQKDBAAAAB9tZGF0EgAKBzgABhAQ0GkyCh/wP///xAAAr3A=")

    @Test fun verifiedIncomingCacheSharingFailureEscapesContentBlameThenRetries() { withFixture(still) { f ->
        var actual: Path? = null
        f.b.validator = { kind, path, record ->
            actual = path
            assertContentEquals(still, Files.readAllBytes(path))
            FileChannel.open(path, READ, NOSHARE_READ).use { validateDesktopLanSyncResource(kind, path, record) }
        }
        val before = f.nativeFiles()
        val failure = assertFailsWith<LanSyncCodecAccessFailure> { f.bn.inspect() }
        assertEquals("SYNC_IMAGE_CODEC_INPUT_IO", failure.message)
        assertIs<java.io.IOException>(failure.cause)
        assertContentEquals(still, Files.readAllBytes(requireNotNull(actual)))
        f.assertNativeFiles(before)
        f.b.validator = ::validateDesktopLanSyncResource
        f.finish()
    } }

    @Test fun signedMalformedAvifRemainsRejectedContentWithoutChangingOriginal() { withFixture(still.copyOf(16)) { f ->
        val before = f.nativeFiles()
        val view = f.bn.inspect()
        val statuses = requireNotNull(view.plan).units.getValue("conversation/s").dependencyStatuses.values
        assertTrue(statuses.any { it.stage == LanSyncGroupDependencyStage.INVALID_CONTENT && it.rejectedPart == LanSyncGroupDependencyPart.ATTACHMENT })
        assertFalse("conversation/s" in requireNotNull(view.plan).advances)
        assertContentEquals(still.copyOf(16), Files.readAllBytes(f.a.data.resolve("images/photo.avif")))
        f.assertNativeFiles(before)
    } }

    @Test fun ordinaryIncomingInspectCancellationEndsItsOwnedChildAndCanRetry() { withFixture(still) { f ->
        val marker = f.root.resolve("incoming-child.pid")
        f.b.validator = { kind, path, record ->
            // The actual AVIF native validator completes first. The controlled JVM child then
            // proves the same process owner/caller bridge while the incoming inspection is busy;
            // this is not a timing-dependent claim of cancellation mid native AV1 decode.
            validateDesktopLanSyncResource(kind, path, record)
            DesktopAvifProcess.run(listOf(Path.of(System.getProperty("java.home"), "bin/java.exe").toString(),
                "-Xmx32m", "-cp", requireNotNull(System.getProperty("ccb.readonly.classpath")),
                SyntheticAvifProcessChild::class.java.name, marker.toString(), "sleep"), 10_000) {
                LanSyncImageValidationCancellation.checkActive(); false
            }
        }
        val before = f.nativeFiles()
        coroutineScope {
            val inspection = async(Dispatchers.Default) { f.bn.inspect() }
            val pid = withTimeout(5000) {
                var found: Long? = null
                while (found == null) {
                    found = if (Files.exists(marker)) Files.readString(marker).trim().toLongOrNull() else null
                    if (found == null) delay(10)
                }
                requireNotNull(found)
            }
            assertTrue(ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
            inspection.cancel()
            withTimeout(5000) { inspection.join() }
            assertTrue(inspection.isCancelled)
            assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
        }
        assertFalse(f.b.gated)
        f.assertNativeFiles(before)
        f.b.validator = ::validateDesktopLanSyncResource
        f.finish()
    } }

    private fun withFixture(bytes: ByteArray, work: suspend (SignedReception) -> Unit) = runBlocking {
        val root = Files.createTempDirectory("synthetic-avif-signed-incoming-").toRealPath()
        try { val f=SignedReception(root,bytes); f.prepare(); work(f) }
        finally { check(root.startsWith(Path.of(System.getProperty("java.io.tmpdir")).toRealPath())); check(root.toFile().deleteRecursively()) }
    }

    private class SignedReception(val root: Path, val bytes: ByteArray) {
        val identities=List(2) { LanSyncTlsIdentity.create() }
        val recipients=identities.map { SyncDeviceEncryptionKey.create(it.fingerprint) }
        val cipher=SyncStreamingCipher.create()
        val members=identities.indices.associate { i -> identities[i].fingerprint to SyncGroupMember(
            Base64.getEncoder().encodeToString(identities[i].certificate.encoded),recipients[i].publicKey.encoded) }
        val unsigned=SyncDeviceLedgerRecord(cipher.group,SyncStoreId.random(),null,1,cipher.epoch,cipher.keyCommitment(),LanSyncScope.schemas.keys,members,emptySet(),"unsigned")
        val genesis=unsigned.copy(signature=Base64.getEncoder().encodeToString(identities[0].signSyncGroupPayload(unsigned.signingBytes())))
        val trust=SyncGroupTrust(cipher.group,genesis.reference(),members.getValue(identities[0].fingerprint).certificate)
        val ledger=SyncDeviceLedger(trust).also { assertEquals(SyncVersionState.ADMITTED,it.offer(genesis)) }
        val backend=FileCiphertextStore(root.resolve("transport"))
        inner class End(val index:Int) {
            val base=Files.createDirectory(root.resolve("node-$index"))
            val data=Files.createDirectory(base.resolve("data"))
            val custody=SyncGroupCustody(Files.createDirectory(base.resolve("custody")),cipher.group,recipients[index],{it.reversedArray()},{it.reversedArray()})
            val runtime=Files.createDirectory(base.resolve("runtime"))
            var validator:(String,Path,LanSyncRecord)->Unit=if(index==1) ::validateDesktopLanSyncResource else {_,_,_->}
            var gated=false
            val workspace=LanSyncWorkspace(data,Files.createDirectory(base.resolve("workspace")),DesktopCharacterResourceStore(data)::resolveOwnedReference,
                resourceReference={_,p->desktopLanSyncResourceReference(data,p)},validateResource={k,p,r->validator(k,p,r)})
            val platform=object:LanSyncPlatform {
                override suspend fun exclusive(work:suspend()->Unit) { check(!gated);gated=true;try {work()} finally {gated=false} }
                override suspend fun reload(sessionIds:Set<String>) {check(gated)}
            }
            val node by lazy { LanSyncGroupNode(runtime,workspace,platform,identities[index],trust,custody,recipients[index],backend,
                {it.reversedArray()},{it.reversedArray()},{emptySet()},{k,p,r->validator(k,p,r)}) }
            suspend fun enroll() {
                val admitted=custody.enroll(trust,listOf(genesis))
                val capsule=SyncGroupKeyDelivery.create(ledger,cipher,identities[index].fingerprint,SyncStoreId.random(),identities[0]::signSyncGroupPayload)
                custody.rememberKey(capsule.openTentative(trust,recipients[index],CiphertextObjectKey(CiphertextObjectKind.COMMIT,capsule.context.objectId)).admit(admitted))
                node.initializeNewEnrollment()
            }
        }
        val a=End(0);val b=End(1);val bn get()=b.node
        suspend fun prepare() {
            a.enroll();b.enroll()
            Files.write(Files.createDirectories(a.data.resolve("images")).resolve("photo.avif"),bytes)
            val storage=JsonFileStorage(a.data)
            storage.saveEntity("character_cards","card",CharacterCard("card","Synthetic",createdAt=1,updatedAt=1),CharacterCard.serializer())
            storage.saveEntity("chat_sessions","s",ChatSession("s","card","Synthetic",createdAt=1,updatedAt=1),ChatSession.serializer())
            storage.saveEntity("chat_messages","s_m",ChatMessage("m","s",MessageRole.USER,"signed text",images=listOf("images/photo.avif"),createdAt=2,updatedAt=2),ChatMessage.serializer())
            val review=a.node.inspect().review(setOf("character_cards/card","conversation/s"))
            val commit=a.node.commit(review,review.requiredBindings)
            a.node.upload(commit.entry.request.operation,backend,SyncDeliveryTarget(SyncDeliveryKind.CLOUD_STORE,SyncStoreId.random()))
            var cursor:CommitCursor?=null
            do { cursor=bn.discover(backend,cursor,1).nextCursor } while(cursor!=null)
        }
        fun nativeFiles():Map<String,ByteArray> = Files.walk(b.data).use { stream ->stream.filter {Files.isRegularFile(it)}.toList().associate {b.data.relativize(it).toString() to Files.readAllBytes(it)} }
        fun assertNativeFiles(before:Map<String,ByteArray>) {val now=nativeFiles();assertEquals(before.keys,now.keys);before.forEach {(k,v)->assertContentEquals(v,now.getValue(k))}}
        suspend fun finish() {
            val view=bn.inspect();val plan=requireNotNull(view.plan)
            assertTrue("conversation/s" in plan.advances)
            assertNotNull(bn.apply(plan))
            val message=requireNotNull(JsonFileStorage(b.data).loadEntity("chat_messages","s_m",ChatMessage.serializer()))
            assertEquals("signed text",message.content)
            assertContentEquals(bytes,Files.readAllBytes(DesktopCharacterResourceStore(b.data).resolveOwnedReference(message.images.single())))
        }
    }
}
