package com.guardianshield.child.util

import com.guardianshield.child.util.FilterRules.Decision
import org.junit.Assert.*
import org.junit.Test

class WebFilterTest {
    private val all = FilterRules(true, blockAdult = true, safeSearch = true, youtubeRestricted = false, blockedDomains = setOf("site.com", "a.b.net"))

    private fun question(name: String, type: Int = 1, extra: ByteArray = ByteArray(0)): ByteArray =
        byteArrayOf(0x12, 0x34, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0) +
            name.split('.').map { byteArrayOf(it.length.toByte()) + it.toByteArray() }.fold(ByteArray(0)) { a, b -> a + b } +
            byteArrayOf(0, 0, type.toByte(), 0, 1) + extra

    private fun packet(dns: ByteArray, port: Int = 53): ByteArray {
        val total = 28 + dns.size
        val head = ByteArray(28)
        head[0] = 0x45; head[2] = (total shr 8).toByte(); head[3] = total.toByte(); head[8] = 64; head[9] = 17
        byteArrayOf(10, 111, 222.toByte(), 1, 10, 111, 222.toByte(), 2).copyInto(head, 12)
        head[20] = 0x9C.toByte(); head[21] = 0x40; head[23] = port.toByte()
        head[24] = ((8 + dns.size) shr 8).toByte(); head[25] = (8 + dns.size).toByte()
        return head + dns
    }

    private fun parse(name: String, type: Int = 1) = packet(question(name, type)).let { DnsMessage.parsePacket(it, it.size)!! }

    private fun sum(data: ByteArray, from: Int, start: Int): Int {
        var s = start
        for (i in from until data.size step 2) s += ((data[i].toInt() and 255) shl 8) + (if (i + 1 < data.size) data[i + 1].toInt() and 255 else 0)
        while (s shr 16 != 0) s = (s and 0xFFFF) + (s shr 16)
        return s
    }

    @Test fun bloqueiaDominioESubdominios() {
        listOf("site.com", "www.site.com", "x.y.site.com", "a.b.net", "c.a.b.net").forEach { assertEquals(it, Decision.Block, all.decide(it)) }
        listOf("outrosite.com", "site.com.br", "b.net", "com").forEach { assertEquals(it, Decision.Resolve(true), all.decide(it)) }
    }

    @Test fun buscaSegura() {
        listOf("www.google.com", "google.com", "www.google.com.br", "www.google.co.uk", "www.google.pt").forEach {
            assertEquals(it, Decision.Redirect("forcesafesearch.google.com"), all.decide(it))
        }
        listOf("mail.google.com", "www.google.com.evil.com", "play.google.com").forEach { assertEquals(it, Decision.Resolve(true), all.decide(it)) }
        // Desligada: vai pro DNS comum, porque o familiar forçaria a busca segura mesmo assim.
        assertEquals(Decision.Resolve(false), all.copy(safeSearch = false).decide("www.google.com"))
        assertEquals(Decision.Resolve(false), all.decide("www.youtube.com"))
        assertEquals(Decision.Redirect("restrictmoderate.youtube.com"), all.copy(youtubeRestricted = true).decide("m.youtube.com"))
    }

    @Test fun adultoDesligadoUsaDnsComum() = assertEquals(Decision.Resolve(false), all.copy(blockAdult = false).decide("exemplo.org"))

    @Test fun soLigaSeTemOQueFiltrar() {
        assertTrue(all.active)
        assertFalse(all.copy(enabled = false).active)
        assertFalse(FilterRules(true, false, false, false, emptySet()).active)
        assertTrue(FilterRules(true, false, false, false, setOf("x.com")).active)
    }

    @Test fun lePerguntaSemLigarPraMaiusculas() {
        val q = parse("WwW.SiTe.CoM", 28)
        assertEquals("www.site.com", q.name)
        assertEquals(28, q.type)
    }

    @Test fun respostaVoltaPraQuemPerguntou() {
        val q = parse("site.com")
        for (message in listOf(DnsMessage.notFound(q), DnsMessage.answer(q, listOf(byteArrayOf(1, 2, 3, 4)), 300))) {
            val out = DnsMessage.packet(q, message)
            assertArrayEquals(byteArrayOf(10, 111, 222.toByte(), 2, 10, 111, 222.toByte(), 1), out.copyOfRange(12, 20))
            assertEquals(53, out[21].toInt())
            assertEquals(0x9C40, ((out[22].toInt() and 255) shl 8) or (out[23].toInt() and 255))
            assertEquals(0xFFFF, sum(out.copyOf(20), 0, 0))
            assertEquals(0xFFFF, sum(out, 20, sum(out.copyOf(20), 12, 0) + 17 + out.size - 20))
            assertTrue(DnsMessage.matches(q.message, message, message.size))
        }
        assertEquals(3, DnsMessage.notFound(q)[3].toInt() and 15)
    }

    @Test fun enderecosVaoEVoltam() {
        val q = parse("www.google.com")
        val ips = listOf(byteArrayOf(1, 2, 3, 4), byteArrayOf(5, 6, 7, 8))
        val found = DnsMessage.addresses(DnsMessage.answer(q, ips, 300), 1)!!
        assertEquals(2, found.size)
        assertArrayEquals(ips[1], found[1])
        assertEquals(emptyList<ByteArray>(), DnsMessage.addresses(DnsMessage.empty(q), 1))
        assertNull(DnsMessage.addresses(DnsMessage.notFound(q), 1))
    }

    @Test fun trocaONomeMantendoOResto() {
        val renamed = DnsMessage.withName(parse("www.google.com", 28), "forcesafesearch.google.com")
        val again = packet(renamed).let { DnsMessage.parsePacket(it, it.size)!! }
        assertEquals("forcesafesearch.google.com", again.name)
        assertEquals(28, again.type)
        assertEquals(0x12, renamed[0].toInt())
    }

    @Test fun lixoNaoDerruba() {
        val good = packet(question("www.site.com", extra = ByteArray(11)))
        for (n in 0..good.size) DnsMessage.parsePacket(good.copyOf(n), n)
        val random = java.util.Random(7)
        repeat(200_000) {
            val p = good.clone()
            repeat(1 + random.nextInt(6)) { p[random.nextInt(p.size)] = random.nextInt().toByte() }
            val q = DnsMessage.parsePacket(p, p.size)
            if (q != null) DnsMessage.packet(q, DnsMessage.answer(q, listOf(ByteArray(4)), 1))
            val dns = p.copyOfRange(28, p.size)
            dns[3] = 0
            DnsMessage.addresses(dns, 1)
            DnsMessage.matches(question("www.site.com"), dns, dns.size)
        }
        assertNull(DnsMessage.parsePacket(packet(question("a.com"), port = 80), 28 + 23))
        // Atalho que aponta pra si mesmo.
        val loop = question("a.com"); loop[12] = 0xC0.toByte(); loop[13] = 12
        assertNull(packet(loop).let { DnsMessage.parsePacket(it, it.size) })
    }
}
