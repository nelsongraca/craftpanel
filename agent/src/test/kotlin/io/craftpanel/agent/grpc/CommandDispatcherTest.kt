package io.craftpanel.agent.grpc

import io.craftpanel.agent.docker.RouterSupervisor
import io.craftpanel.agent.grpc.handlers.*
import io.craftpanel.proto.*
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CommandDispatcherTest :
    FunSpec({
        val out = mockk<AgentOutbound>(relaxed = true)

        val container = mockk<ContainerHandler>(relaxed = true)
        val desired = mockk<DesiredStateHandler>(relaxed = true)
        val backup = mockk<BackupHandler>(relaxed = true)
        val migration = mockk<MigrationHandler>(relaxed = true)
        val file = mockk<FileHandler>(relaxed = true)
        val console = mockk<ConsoleHandler>(relaxed = true)
        val bulkClient = mockk<BulkDataClient>(relaxed = true)
        val runtimeSettings = mockk<RuntimeSettingsHandler>(relaxed = true)
        val routerSupervisor = mockk<RouterSupervisor>(relaxed = true)

        val dispatcher = CommandDispatcher(
            container = container,
            desired = desired,
            backup = backup,
            migration = migration,
            file = file,
            console = console,
            bulkClient = bulkClient,
            runtimeSettings = runtimeSettings,
            routerSupervisor = routerSupervisor
        )

        test("routes desired-state envelope to DesiredStateHandler and remove/shutdown to ContainerHandler") {
            val teardown = slot<suspend () -> Unit>()
            coEvery { desired.removeServer(any(), capture(teardown)) } coAnswers { teardown.captured.invoke() }

            runTest {
                dispatcher.dispatch(
                    masterMessage {
                        serverDesiredState = serverDesiredState {}
                    },
                    out,
                    this
                )
                dispatcher.dispatch(
                    masterMessage { removeContainer = removeContainerCommand { serverId = "srv-1" } },
                    out,
                    this
                )
                dispatcher.dispatch(masterMessage { shutdown = shutdownCommand {} }, out, this)
                advanceUntilIdle()

                coVerify { desired.handleDesiredState(any()) }
                coVerify { desired.removeServer("srv-1", any()) }
                coVerify { container.handleRemove(match { it.serverId == "srv-1" }, out) }
                coVerify { container.handleShutdown(any(), out) }
            }
        }

        test("routes backup commands to BackupHandler") {
            runTest {
                dispatcher.dispatch(masterMessage { triggerBackup = triggerBackupCommand {} }, out, this)
                dispatcher.dispatch(masterMessage { deleteBackup = deleteBackupCommand {} }, out, this)
                advanceUntilIdle()

                coVerify { backup.handleTriggerBackup(any(), out) }
                coVerify { backup.handleDeleteBackup(any()) }
            }
        }

        test("routes migration commands to MigrationHandler") {
            runTest {
                dispatcher.dispatch(masterMessage { prepareRsyncReceive = prepareRsyncReceiveCommand {} }, out, this)
                dispatcher.dispatch(masterMessage { startRsync = startRsyncCommand {} }, out, this)
                dispatcher.dispatch(masterMessage { sendRcon = sendRconCommand {} }, out, this)
                advanceUntilIdle()

                coVerify { migration.handlePrepareRsyncReceive(any(), out) }
                coVerify { migration.handleStartRsync(any(), out) }
                coVerify { migration.handleSendRcon(any()) }
            }
        }

        test("routes console commands to ConsoleHandler") {
            runTest {
                dispatcher.dispatch(masterMessage { consoleAttach = consoleAttach {} }, out, this)
                dispatcher.dispatch(masterMessage { consoleInput = consoleInput {} }, out, this)
                dispatcher.dispatch(masterMessage { consoleDetach = consoleDetach {} }, out, this)
                dispatcher.dispatch(masterMessage { fetchContainerLogs = fetchContainerLogsRequest {} }, out, this)
                advanceUntilIdle()

                coVerify { console.handleConsoleAttach(any(), out) }
                verify { console.handleConsoleInput(any()) }
                verify { console.handleConsoleDetach(any()) }
                coVerify { console.handleFetchContainerLogs(any(), out) }
            }
        }

        test("routes unary file commands to FileHandler") {
            runTest {
                dispatcher.dispatch(masterMessage { listFiles = listFilesRequest {} }, out, this)
                dispatcher.dispatch(masterMessage { readFile = readFileRequest {} }, out, this)
                dispatcher.dispatch(masterMessage { writeFile = writeFileRequest {} }, out, this)
                dispatcher.dispatch(masterMessage { deleteFile = deleteFileRequest {} }, out, this)
                dispatcher.dispatch(masterMessage { makeDirectory = makeDirectoryRequest {} }, out, this)
                dispatcher.dispatch(masterMessage { moveFile = moveFileRequest {} }, out, this)
                dispatcher.dispatch(masterMessage { copyFile = copyFileRequest {} }, out, this)
                advanceUntilIdle()

                coVerify { file.handleListFiles(any(), out) }
                coVerify { file.handleReadFile(any(), out) }
                coVerify { file.handleWriteFile(any(), out) }
                coVerify { file.handleDeleteFile(any(), out) }
                coVerify { file.handleMakeDirectory(any(), out) }
                coVerify { file.handleMoveFile(any(), out) }
                coVerify { file.handleCopyFile(any(), out) }
            }
        }

        test("routes bulk file commands with bulk client") {
            runTest {
                dispatcher.dispatch(masterMessage { downloadFile = downloadFileCommand { requestId = "r" } }, out, this)
                dispatcher.dispatch(masterMessage { uploadFiles = uploadFilesCommand { requestId = "r" } }, out, this)
                dispatcher.dispatch(masterMessage { downloadBackup = downloadBackupCommand { requestId = "r" } }, out, this)
                advanceUntilIdle()

                coVerify { file.handleDownloadFile(any(), bulkClient, out) }
                coVerify { file.handleUploadFiles(any(), bulkClient, out) }
                coVerify { file.handleDownloadBackup(any(), bulkClient, out) }
            }
        }

        test("routes rebuild_symlinks to both handler rebuild methods") {
            val builder = RebuildSymlinksCommand.newBuilder()
            builder.addServersBuilder()
                .setServerId("s1")
                .setServerName("world")
            builder.addBackupsBuilder()
                .setBackupId("b1")
                .setServerId("s1")
                .setServerName("world")
                .setCreatedAtFormatted("2026-07-18_16-00-00")
                .setFilePath("/tmp/b1.tar.gz")
            val cmd = masterMessage { rebuildSymlinks = builder.build() }
            runTest {
                dispatcher.dispatch(cmd, out, this)

                coVerify { container.rebuildServerSymlinks(any()) }
                coVerify { backup.rebuildBackupSymlinks(any()) }
            }
        }

        test("unhandled message does not throw") {
            runTest {
                dispatcher.dispatch(masterMessage {}, out, this)
            }
        }

        test("SYNC entries run inline; CONCURRENT entries launch on scope") {
            var syncRan = false
            every { console.handleConsoleDetach(any()) } answers { syncRan = true }

            var desiredRan = false
            every { desired.handleDesiredState(any()) } answers { desiredRan = true }

            var concurrentRan = false
            coEvery { routerSupervisor.recreateNow() } coAnswers { concurrentRan = true }

            runTest {
                dispatcher.dispatch(masterMessage { consoleDetach = consoleDetach {} }, out, this)
                syncRan shouldBe true

                dispatcher.dispatch(masterMessage { serverDesiredState = serverDesiredState {} }, out, this)
                desiredRan shouldBe true

                dispatcher.dispatch(masterMessage { recreateRouter = recreateRouterCommand {} }, out, this)
                concurrentRan shouldBe false
                advanceUntilIdle()
                concurrentRan shouldBe true
            }
        }

        test("console input is CONCURRENT — does not run inline") {
            var inputRan = false
            every { console.handleConsoleInput(any()) } answers { inputRan = true }

            runTest {
                dispatcher.dispatch(masterMessage { consoleInput = consoleInput {} }, out, this)
                inputRan shouldBe false
                advanceUntilIdle()
                inputRan shouldBe true
            }
        }

        test("non-CancellationException in SYNC entry is swallowed") {
            every { console.handleConsoleDetach(any()) } throws RuntimeException("boom")
            runTest {
                dispatcher.dispatch(masterMessage { consoleDetach = consoleDetach {} }, out, this)
            }
        }

        test("CancellationException propagates from SYNC entry") {
            every { console.handleConsoleDetach(any()) } throws CancellationException("cancel")
            shouldThrow<CancellationException> {
                runTest {
                    dispatcher.dispatch(masterMessage { consoleDetach = consoleDetach {} }, out, this)
                }
            }
        }

        test("handler exception in CONCURRENT entry does not escape dispatch") {
            coEvery { routerSupervisor.recreateNow() } throws RuntimeException("boom")
            runTest {
                dispatcher.dispatch(masterMessage { recreateRouter = recreateRouterCommand {} }, out, this)
                advanceUntilIdle()

                dispatcher.dispatch(masterMessage { recreateRouter = recreateRouterCommand {} }, out, this)
                advanceUntilIdle()
            }
        }
    })
