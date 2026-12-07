package dev.tvlink.protocol

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.nio.file.Files
import java.nio.file.Paths

class UdpAudioR4RegressionTest {
    @Test fun pairActivitiesForwardUdpOnlyWithinValidTokenBranch() {
        val root = Paths.get(System.getProperty("user.dir")).let { if(Files.exists(it.resolve("phone"))) it else it.parent }
        for (module in listOf("phone", "tv-receiver")) {
            val role = if(module == "phone") "phone" else "receiver"
            val source = Files.readString(root.resolve("$module/src/main/kotlin/dev/tvlink/$role/PairActivity.kt"))
            val engine = source.substringAfter("private fun launchEngine()").substringBefore("engine.launch(next)")
            val branch = engine.substringAfter("if (token != null) {").substringBefore("\n            }")
            val transfer = "next.putExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_UDP_EXTRA,intent.getBooleanExtra(dev.tvlink.diagnostics.SessionDebug.AUDIO_UDP_EXTRA,false))"
            assertEquals(module, 1, Regex(Regex.escape(transfer)).findAll(source).count())
            assertTrue(module, branch.contains(transfer))
            assertFalse(module, engine.substringBefore("if (token != null)").contains("AUDIO_UDP_EXTRA"))
        }
    }
    @Test(timeout=8000) fun authenticatedChildIdleHasNoReadDeadlineAndCloseInterruptsBothPeers() {
        val executor = Executors.newFixedThreadPool(2)
        val code = SecureLink.newCode()
        try {
            ServerSocket(0,1,InetAddress.getLoopbackAddress()).use { server ->
                val accepted=executor.submit<SecureLink> { SecureLink.authenticate(server.accept(),code,false) }
                SecureLink.authenticate(Socket(InetAddress.getLoopbackAddress(),server.localPort),code,true).use { phone ->
                    accepted.get(3,TimeUnit.SECONDS).use { tv ->
                        assertEquals(5000,phone.diagnosticSocket.soTimeout)
                        assertEquals(5000,tv.diagnosticSocket.soTimeout)
                        val binding=UdpAudioBinding(ByteArray(16) { it.toByte() },7,1)
                        UdpAudioTransport(binding) { true }.use { sender ->
                            UdpAudioTransport(binding) { true }.use { receiver ->
                                val ready=executor.submit { receiver.tv(tv) }
                                sender.phone(phone);ready.get(3,TimeUnit.SECONDS)
                                assertEquals(0,phone.diagnosticSocket.soTimeout)
                                assertEquals(0,tv.diagnosticSocket.soTimeout)
                                val phoneRead=executor.submit { phone.read() }
                                val tvRead=executor.submit { tv.read() }
                                // Property asserts the absence of a five-second timeout without a long sleep.
                                sender.close();receiver.close()
                                assertThrows(java.util.concurrent.ExecutionException::class.java) { phoneRead.get(1,TimeUnit.SECONDS) }
                                assertThrows(java.util.concurrent.ExecutionException::class.java) { tvRead.get(1,TimeUnit.SECONDS) }
                            }
                        }
                    }
                }
            }
        } finally { executor.shutdownNow();code.fill(0) }
    }
    @Test(timeout=6000) fun failedChildNegotiationDoesNotRelaxHandshakeDeadline() {
        val executor=Executors.newSingleThreadExecutor();val code=SecureLink.newCode()
        try {
            ServerSocket(0,1,InetAddress.getLoopbackAddress()).use { server ->
                val accepted=executor.submit<SecureLink> { SecureLink.authenticate(server.accept(),code,false) }
                SecureLink.authenticate(Socket(InetAddress.getLoopbackAddress(),server.localPort),code,true).use { phone ->
                    accepted.get(3,TimeUnit.SECONDS).use { tv ->
                        val binding=UdpAudioBinding(ByteArray(16),7,1)
                        UdpAudioTransport(binding) { true }.use { sender ->
                            val pending=executor.submit { sender.phone(phone) }
                            assertEquals(SecureLink.Type.AUDIO_UDP_REQUEST,tv.read().type)
                            assertEquals(5000,phone.diagnosticSocket.soTimeout)
                            tv.write(SecureLink.Type.AUDIO_UDP_OFFER,8,ByteArray(100))
                            assertThrows(java.util.concurrent.ExecutionException::class.java) { pending.get(1,TimeUnit.SECONDS) }
                            assertTrue(phone.diagnosticSocket.isClosed)
                            assertEquals(5000,tv.diagnosticSocket.soTimeout)
                        }
                    }
                }
            }
        } finally { executor.shutdownNow();code.fill(0) }
    }
}
