package io.craftpanel.master.grpc

import com.google.protobuf.ByteString
import io.craftpanel.master.service.NodeRegistrationService
import io.craftpanel.proto.BulkChunk
import io.craftpanel.proto.bulkChunk
import io.craftpanel.proto.bulkTransferInit
import io.grpc.Status
import io.grpc.StatusException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield

class BulkDataServiceImplTest :
    FunSpec({

        fun service(nodeKeyValid: Boolean = true): BulkDataServiceImpl {
            val nodeRegistrationService = mockk<NodeRegistrationService>()
            every { nodeRegistrationService.isActive(any()) } returns nodeKeyValid
            return BulkDataServiceImpl(nodeRegistrationService)
        }

        // ── download path (agent → master) ────────────────────────────────────

        test("streamToMaster delivers chunks to registered download flow") {
            val svc = service()
            val transferId = "dl-001"
            val downloadFlow = svc.registerDownload(transferId)

            val chunks = flow {
                emit(
                    bulkChunk {
                        this.transferId = transferId
                        nodeKey = "valid-key"
                        data = ByteString.copyFromUtf8("hello")
                        isLast = false
                    }
                )
                emit(
                    bulkChunk {
                        this.transferId = transferId
                        nodeKey = "valid-key"
                        data = ByteString.copyFromUtf8(" world")
                        isLast = true
                    }
                )
            }

            val received = mutableListOf<ByteArray>()
            runTest {
                launch { svc.streamToMaster(chunks) }
                downloadFlow.toList(received)
            }

            received.size shouldBe 2
            String(received[0]) shouldBe "hello"
            String(received[1]) shouldBe " world"
        }

        test("streamToMaster with unknown transferId propagates NOT_FOUND") {
            val svc = service()

            val chunks = flow {
                emit(
                    bulkChunk {
                        transferId = "no-such-id"
                        nodeKey = "valid-key"
                        data = ByteString.copyFromUtf8("data")
                        isLast = true
                    }
                )
            }

            runTest {
                val ex = shouldThrow<StatusException> { svc.streamToMaster(chunks) }
                ex.status.code shouldBe Status.NOT_FOUND.code
            }
        }

        test("streamToMaster with invalid node key propagates UNAUTHENTICATED and cleans up pending download") {
            val svc = service(nodeKeyValid = false)
            val transferId = "dl-002"
            svc.registerDownload(transferId)

            val chunks = flow {
                emit(
                    bulkChunk {
                        this.transferId = transferId
                        nodeKey = "bad-key"
                        data = ByteString.copyFromUtf8("secret")
                        isLast = true
                    }
                )
            }

            runTest {
                val ex = shouldThrow<StatusException> { svc.streamToMaster(chunks) }
                ex.status.code shouldBe Status.UNAUTHENTICATED.code
                svc.hasPendingDownload(transferId) shouldBe false
            }
        }

        test("streamToMaster rethrows cancellation and cleans up pending download") {
            val svc = service()
            val transferId = "dl-cancel-stream"
            svc.registerDownload(transferId)

            val chunks = flow<BulkChunk> {
                emit(
                    bulkChunk {
                        this.transferId = transferId
                        nodeKey = "valid-key"
                        data = ByteString.copyFromUtf8("partial")
                        isLast = false
                    }
                )
                throw CancellationException("cancelled")
            }

            runTest {
                shouldThrow<CancellationException> { svc.streamToMaster(chunks) }
                svc.hasPendingDownload(transferId) shouldBe false
            }
        }

        test("cancelDownload closes the download flow") {
            val svc = service()
            val transferId = "dl-cancel"
            val downloadFlow = svc.registerDownload(transferId)

            val collected = mutableListOf<ByteArray>()
            runTest {
                val job = launch { downloadFlow.toList(collected) }
                svc.cancelDownload(transferId)
                job.join()
            }

            collected.isEmpty() shouldBe true
        }

        // ── upload path (master → agent) ──────────────────────────────────────

        test("receiveFromMaster emits framed upload chunks and a final isLast chunk") {
            val svc = service()
            val transferId = "ul-001"
            val channel = svc.registerUpload(transferId)

            channel.send(UploadFrame.FileStart("/a.txt"))
            channel.send(UploadFrame.Data("hello ".toByteArray()))
            channel.send(UploadFrame.Data("world".toByteArray()))
            channel.send(UploadFrame.FileEnd)
            channel.send(UploadFrame.FileStart("/nested/b.txt"))
            channel.send(UploadFrame.Data("second".toByteArray()))
            channel.send(UploadFrame.FileEnd)
            channel.close()

            val init = bulkTransferInit {
                this.transferId = transferId
                nodeKey = "valid-key"
            }

            runTest {
                val chunks = svc.receiveFromMaster(init)
                    .toList()
                chunks.size shouldBe 8 // 3 + 3 framed chunks + final isLast

                chunks[0].filePath shouldBe "/a.txt"
                String(chunks[1].data.toByteArray()) shouldBe "hello "
                String(chunks[2].data.toByteArray()) shouldBe "world"
                chunks[3].fileEnd shouldBe true

                chunks[4].filePath shouldBe "/nested/b.txt"
                String(chunks[5].data.toByteArray()) shouldBe "second"
                chunks[6].fileEnd shouldBe true

                chunks[7].isLast shouldBe true
                chunks.dropLast(1).none { it.isLast } shouldBe true
            }
        }

        test("cancelUpload closes the pending channel and unblocks a waiting pump") {
            val svc = service()
            val transferId = "ul-cancel"
            val channel = svc.registerUpload(transferId)

            // Fill the bounded channel so the next send would suspend.
            repeat(16) { channel.trySend(UploadFrame.Data(ByteArray(1))).isSuccess shouldBe true }

            runTest {
                val job = launch { runCatching { channel.send(UploadFrame.Data(ByteArray(1))) } }
                svc.cancelUpload(transferId)
                channel.isClosedForSend shouldBe true
                job.join()
            }
        }

        test("receiveFromMaster closes the upload channel when the collector is cancelled") {
            val svc = service()
            val transferId = "ul-abort"
            val channel = svc.registerUpload(transferId)
            val init = bulkTransferInit {
                this.transferId = transferId
                nodeKey = "valid-key"
            }

            runTest {
                val job = launch { svc.receiveFromMaster(init).collect { } }
                yield() // let the collector enter the flow body before cancelling
                job.cancelAndJoin()
            }

            channel.isClosedForSend shouldBe true
        }

        test("receiveFromMaster with invalid node key throws StatusException") {
            val svc = service(nodeKeyValid = false)
            val init = bulkTransferInit {
                transferId = "ul-002"
                nodeKey = "bad-key"
            }

            runTest {
                val ex = shouldThrow<StatusException> {
                    svc.receiveFromMaster(init)
                        .toList()
                }
                ex.status.code shouldBe Status.UNAUTHENTICATED.code
            }
        }

        test("receiveFromMaster with unknown transferId throws StatusException") {
            val svc = service()
            val init = bulkTransferInit {
                transferId = "no-such-upload"
                nodeKey = "valid-key"
            }

            runTest {
                val ex = shouldThrow<StatusException> {
                    svc.receiveFromMaster(init)
                        .toList()
                }
                ex.status.code shouldBe Status.NOT_FOUND.code
            }
        }
    })
