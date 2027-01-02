package com.guardianshield.child.services

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.VpnService
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import com.guardianshield.child.util.DnsMessage
import com.guardianshield.child.util.FilterRules
import com.guardianshield.child.util.WebFilter
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/**
 * Filtro de sites. É uma VPN só no nome: a única rota dela é um endereço de DNS que não existe
 * ([DNS_ADDRESS]), então passa por aqui apenas a pergunta "onde fica o site tal?". Vídeos, jogos
 * e páginas continuam indo direto pra internet, sem ficar mais lentos nem passar pelo app.
 *
 * O Android mantém o serviço vivo enquanto a VPN está aberta. Quem liga e desliga é o WebFilter.
 */
class VpnFilterService : VpnService() {

    companion object {
        private const val TAG = "GuardianShieldFiltro"
        private const val OWN_ADDRESS = "10.111.222.1"
        private const val DNS_ADDRESS = "10.111.222.2"
        // Cloudflare: o familiar já esconde sites adultos e perigosos; o comum não esconde nada.
        private val FAMILY_DNS = listOf("1.1.1.3", "1.0.0.3")
        private val PLAIN_DNS = listOf("1.1.1.1", "1.0.0.1")
        private const val MAX_MESSAGE = 4096
        private const val UDP_TIMEOUT_MS = 2_000
        private const val SAFE_TTL_SECONDS = 300
        private const val SWITCH_DELAY_MS = 600L

        @Volatile private var current: VpnFilterService? = null

        val isRunning get() = current?.session != null

        private val main = Handler(Looper.getMainLooper())
        private var bound = false
        private val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {}
            override fun onServiceDisconnected(name: ComponentName?) {}
        }

        /**
         * Liga o filtro ou troca as regras dele. Por ligação (bind) e não startService, que o Android
         * pode recusar quando o app está em segundo plano.
         */
        fun update(context: Context) {
            val app = context.applicationContext
            main.post {
                val running = current
                if (running != null) running.refresh()
                else if (!bound) bound = app.bindService(Intent(app, VpnFilterService::class.java), connection, Context.BIND_AUTO_CREATE)
            }
        }

        fun stop(context: Context) {
            val app = context.applicationContext
            main.post {
                current?.close()
                if (bound) app.unbindService(connection)
                bound = false
            }
        }
    }

    /** Uma VPN aberta com certas regras. Regra nova = sessão nova (ver [refresh]). */
    private class Session(val tunnel: ParcelFileDescriptor, val rules: FilterRules) {
        // Escrever aqui acorda a leitura, que de outro jeito ficaria presa esperando pacote.
        val wake: Array<FileDescriptor> = Os.pipe()
        val output = FileOutputStream(tunnel.fileDescriptor)
        @Volatile var open = true
    }

    @Volatile private var session: Session? = null
    private var switching = false

    private val workers = ThreadPoolExecutor(0, 32, 20, TimeUnit.SECONDS, SynchronousQueue())

    override fun onCreate() {
        super.onCreate()
        current = this
        refresh()
    }

    override fun onBind(intent: Intent?): IBinder = super.onBind(intent) ?: Binder()

    /** Só o Android chama, quando a "VPN sempre ativa" está marcada nas configurações. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        refresh()
        // Se o processo morrer, o serviço de acessibilidade (sempre vivo) religa.
        return START_NOT_STICKY
    }

    private fun refresh() {
        val rules = WebFilter.rules(this)
        val running = session
        when {
            !rules.active -> close()
            switching || running?.rules == rules -> {}
            running == null -> open(rules)
            else -> {
                // Fecha e só depois abre: trocando direto, o Android considera que é a mesma rede e
                // continua usando os endereços guardados. Um site recém-bloqueado ainda abriria.
                switching = true
                finish(running)
                session = null
                main.postDelayed({
                    switching = false
                    if (current === this) refresh()
                }, SWITCH_DELAY_MS)
            }
        }
    }

    private fun open(rules: FilterRules) {
        try {
            val builder = Builder()
                .setSession("GuardianShield: filtro de sites")
                .addAddress(OWN_ADDRESS, 32)
                .addRoute(DNS_ADDRESS, 32)
                .addDnsServer(DNS_ADDRESS)
                // Sem isto o Android cortaria o IPv6, que não tem rota aqui.
                .allowFamily(OsConstants.AF_INET6)
                .setMtu(MAX_MESSAGE + 28)
                .setBlocking(false)
                // O próprio app fala direto com a internet: o pai sempre consegue mudar as regras.
                .addDisallowedApplication(packageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)
            val tunnel = builder.establish()
            if (tunnel == null) { // a autorização foi retirada
                close()
                return
            }
            val next = Session(tunnel, rules)
            session = next
            Thread({ readLoop(next) }, "filtro-dns").start()
        } catch (e: Exception) {
            Log.e(TAG, "Não deu pra ligar o filtro", e)
            close()
        }
    }

    private fun close() {
        session?.let { finish(it) }
        session = null
        stopSelf()
    }

    private fun finish(old: Session) {
        old.open = false
        try { Os.write(old.wake[1], byteArrayOf(1), 0, 1) } catch (e: Exception) { }
    }

    private fun readLoop(session: Session) {
        val packet = ByteArray(MAX_MESSAGE + 28)
        val tunnel = session.tunnel.fileDescriptor
        val polls = arrayOf(
            StructPollfd().apply { fd = tunnel; events = OsConstants.POLLIN.toShort() },
            StructPollfd().apply { fd = session.wake[0]; events = OsConstants.POLLIN.toShort() }
        )
        try {
            while (session.open) {
                try {
                    Os.poll(polls, -1)
                    if (!session.open) break
                    val length = Os.read(tunnel, packet, 0, packet.size)
                    if (length <= 0) break
                    val query = DnsMessage.parsePacket(packet, length) ?: continue
                    try {
                        workers.execute { reply(session, query) }
                    } catch (e: RejectedExecutionException) {
                        // Perguntas demais de uma vez: quem perguntou repete sozinho.
                    }
                } catch (e: ErrnoException) {
                    if (e.errno != OsConstants.EAGAIN && e.errno != OsConstants.EINTR) throw e
                }
            }
        } catch (e: Exception) {
            if (session.open) Log.w(TAG, "Leitura do filtro parou", e)
        }
        // Fechar por aqui garante que ninguém está lendo o canal nessa hora.
        val stoppedAlone = session.open
        session.open = false
        synchronized(session) {
            try { session.tunnel.close() } catch (e: Exception) { }
        }
        session.wake.forEach { try { Os.close(it) } catch (e: Exception) { } }
        // Parou sozinho: sai do ar pra o WebFilter religar no próximo ciclo.
        if (stoppedAlone && this.session === session) this.session = null
    }

    private fun reply(session: Session, query: DnsMessage.Query) {
        val message = try {
            when (val decision = session.rules.decide(query.name)) {
                FilterRules.Decision.Block -> DnsMessage.notFound(query)
                is FilterRules.Decision.Redirect -> redirect(query, decision.host)
                is FilterRules.Decision.Resolve -> ask(query.message, if (decision.family) FAMILY_DNS else PLAIN_DNS) ?: DnsMessage.failure(query)
            }
        } catch (e: Exception) {
            DnsMessage.failure(query)
        }
        synchronized(session) {
            if (!session.open) return
            try { session.output.write(DnsMessage.packet(query, message)) } catch (e: Exception) { }
        }
    }

    private fun redirect(query: DnsMessage.Query, host: String): ByteArray {
        // Outros tipos (ex: HTTPS) trariam um atalho pro endereço normal.
        if (query.type != DnsMessage.TYPE_A && query.type != DnsMessage.TYPE_AAAA) return DnsMessage.empty(query)
        val response = ask(DnsMessage.withName(query, host), PLAIN_DNS) ?: return DnsMessage.failure(query)
        val addresses = DnsMessage.addresses(response, query.type) ?: return DnsMessage.failure(query)
        return DnsMessage.answer(query, addresses, SAFE_TTL_SECONDS)
    }

    /** Pergunta ao DNS de verdade. Redes que barram DNS de fora costumam deixar passar por HTTPS. */
    private fun ask(request: ByteArray, servers: List<String>): ByteArray? =
        servers.firstNotNullOfOrNull { askUdp(request, it) } ?: askHttps(request, servers.first())

    private fun askUdp(request: ByteArray, server: String): ByteArray? = try {
        DatagramSocket().use { socket ->
            protect(socket)
            socket.connect(InetAddress.getByName(server), 53)
            socket.send(DatagramPacket(request, request.size))
            val buffer = ByteArray(MAX_MESSAGE)
            val deadline = System.nanoTime() + UDP_TIMEOUT_MS * 1_000_000L
            var found: ByteArray? = null
            while (found == null) {
                val left = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
                if (left <= 0) break
                socket.soTimeout = left
                val answer = DatagramPacket(buffer, buffer.size)
                socket.receive(answer)
                if (DnsMessage.matches(request, buffer, answer.length)) found = buffer.copyOf(answer.length)
            }
            found
        }
    } catch (e: Exception) {
        null
    }

    private fun askHttps(request: ByteArray, server: String): ByteArray? = try {
        val connection = URL("https://$server/dns-query").openConnection() as HttpsURLConnection
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.connectTimeout = 3_000
        connection.readTimeout = 3_000
        connection.setRequestProperty("Content-Type", "application/dns-message")
        connection.setRequestProperty("Accept", "application/dns-message")
        connection.outputStream.use { it.write(request) }
        val body = if (connection.responseCode == 200) connection.inputStream.use { it.readBytes() } else null
        body?.takeIf { it.size <= MAX_MESSAGE && DnsMessage.matches(request, it, it.size) }
    } catch (e: Exception) {
        null
    }

    /** Alguém desligou a VPN nas configurações, ou outro app de VPN entrou no lugar. */
    override fun onRevoke() {
        close()
        ParentalAccessibilityService.instance?.reportWebFilter()
    }

    override fun onDestroy() {
        session?.let { finish(it) }
        session = null
        if (current === this) current = null
        workers.shutdown()
        super.onDestroy()
    }
}
