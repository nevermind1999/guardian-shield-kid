package com.guardianshield.child.util

/**
 * Lê e monta os pacotes que passam pelo filtro de sites (ver VpnFilterService). Sem nada do
 * Android de propósito, pra dar pra testar fora do celular. Pacote estranho devolve null em
 * vez de estourar: o conteúdo vem da rede.
 */
object DnsMessage {
    const val TYPE_A = 1
    const val TYPE_AAAA = 28

    private const val RCODE_OK = 0
    private const val RCODE_SERVER_FAILURE = 2
    private const val RCODE_NO_SUCH_NAME = 3
    private const val UDP = 17

    /** Uma pergunta que um app mandou, com o endereço de quem perguntou pra devolver a resposta. */
    class Query(
        val message: ByteArray,
        val name: String,
        val type: Int,
        /** Onde termina a pergunta dentro de [message]. */
        internal val questionEnd: Int,
        internal val sourceIp: ByteArray,
        internal val targetIp: ByteArray,
        internal val sourcePort: Int,
        internal val targetPort: Int
    )

    /** Pacote IPv4/UDP pra porta 53 com uma pergunta só; qualquer outra coisa é null. */
    fun parsePacket(packet: ByteArray, length: Int): Query? {
        if (length < 20 || (packet[0].toInt() and 0xF0) != 0x40) return null
        val ipHeader = (packet[0].toInt() and 0x0F) * 4
        if (ipHeader < 20 || length < ipHeader + 8 || packet[9].toInt() != UDP) return null
        // Fragmentado: uma pergunta de DNS nunca é.
        if (u16(packet, 6) and 0x3FFF != 0) return null
        val targetPort = u16(packet, ipHeader + 2)
        val udpLength = u16(packet, ipHeader + 4)
        if (targetPort != 53 || udpLength < 8 || ipHeader + udpLength > length) return null
        val message = packet.copyOfRange(ipHeader + 8, ipHeader + udpLength)
        // QR=0 (pergunta), opcode 0, exatamente uma pergunta.
        if (message.size < 12 || (message[2].toInt() and 0xF8) != 0 || u16(message, 4) != 1) return null
        val (name, end) = readName(message, 12) ?: return null
        if (end + 4 > message.size) return null
        return Query(
            message, name, u16(message, end), end + 4,
            packet.copyOfRange(12, 16), packet.copyOfRange(16, 20), u16(packet, ipHeader), targetPort
        )
    }

    /** "Esse site não existe". */
    fun notFound(query: Query) = header(query, RCODE_NO_SUCH_NAME, 0)

    /** "O site existe, mas não tem esse tipo de endereço". */
    fun empty(query: Query) = header(query, RCODE_OK, 0)

    fun failure(query: Query) = header(query, RCODE_SERVER_FAILURE, 0)

    /** Responde a pergunta com endereços (4 bytes cada pra A, 16 pra AAAA). */
    fun answer(query: Query, addresses: List<ByteArray>, ttlSeconds: Int): ByteArray {
        val head = header(query, RCODE_OK, addresses.size)
        val records = addresses.map { address ->
            byteArrayOf(
                0xC0.toByte(), 12, // o nome é o mesmo da pergunta, que começa no byte 12
                (query.type shr 8).toByte(), query.type.toByte(), 0, 1,
                (ttlSeconds shr 24).toByte(), (ttlSeconds shr 16).toByte(), (ttlSeconds shr 8).toByte(), ttlSeconds.toByte(),
                (address.size shr 8).toByte(), address.size.toByte()
            ) + address
        }
        return records.fold(head) { all, record -> all + record }
    }

    /** A mesma pergunta, com outro nome. */
    fun withName(query: Query, name: String): ByteArray {
        val labels = name.split('.').fold(ByteArray(0)) { all, label ->
            all + byteArrayOf(label.length.toByte()) + label.toByteArray(Charsets.US_ASCII)
        }
        val head = query.message.copyOfRange(0, 12)
        // Sem registros extras (EDNS): a resposta é curta.
        for (i in 6..11) head[i] = 0
        return head + labels + byteArrayOf(0) + query.message.copyOfRange(query.questionEnd - 4, query.questionEnd)
    }

    /** Os endereços do tipo pedido dentro de uma resposta; null se ela não presta. */
    fun addresses(response: ByteArray, type: Int): List<ByteArray>? {
        if (response.size < 12 || (response[3].toInt() and 0x0F) != RCODE_OK) return null
        var at = 12
        repeat(u16(response, 4)) { at = skipName(response, at)?.plus(4) ?: return null }
        val found = mutableListOf<ByteArray>()
        val size = if (type == TYPE_A) 4 else 16
        repeat(u16(response, 6)) {
            at = skipName(response, at) ?: return null
            if (at + 10 > response.size) return null
            val recordType = u16(response, at)
            val dataLength = u16(response, at + 8)
            at += 10
            if (at + dataLength > response.size) return null
            if (recordType == type && dataLength == size) found += response.copyOfRange(at, at + dataLength)
            at += dataLength
        }
        return found
    }

    /** A resposta é desta pergunta? (mesmo número e mesma pergunta, sem ligar pra maiúsculas) */
    fun matches(request: ByteArray, response: ByteArray, length: Int): Boolean {
        if (length < 12 || request[0] != response[0] || request[1] != response[1]) return false
        if ((response[2].toInt() and 0x80) == 0) return false
        val asked = readName(request, 12)?.first ?: return false
        return u16(response, 4) == 0 || readName(response.copyOf(length), 12)?.first == asked
    }

    /** Põe a resposta num pacote IPv4/UDP de volta pra quem perguntou. */
    fun packet(query: Query, message: ByteArray): ByteArray {
        val total = 28 + message.size
        val out = ByteArray(total)
        out[0] = 0x45
        put16(out, 2, total)
        out[6] = 0x40 // não fragmentar
        out[8] = 64
        out[9] = UDP.toByte()
        query.targetIp.copyInto(out, 12)
        query.sourceIp.copyInto(out, 16)
        put16(out, 10, checksum(out, 0, 20, 0))
        put16(out, 20, query.targetPort)
        put16(out, 22, query.sourcePort)
        put16(out, 24, 8 + message.size)
        message.copyInto(out, 28)
        val pseudoHeader = u16(out, 12) + u16(out, 14) + u16(out, 16) + u16(out, 18) + UDP + 8 + message.size
        put16(out, 26, checksum(out, 20, total, pseudoHeader).let { if (it == 0) 0xFFFF else it })
        return out
    }

    private fun header(query: Query, rcode: Int, answers: Int): ByteArray {
        val out = query.message.copyOfRange(0, query.questionEnd)
        out[2] = (0x80 or (out[2].toInt() and 0x01)).toByte() // resposta, mantendo "recursão pedida"
        out[3] = (0x80 or rcode).toByte()
        put16(out, 6, answers)
        put16(out, 8, 0)
        put16(out, 10, 0)
        return out
    }

    /** Nome em minúsculas e a posição logo depois dele. Segue os atalhos ("ponteiros") do DNS. */
    private fun readName(data: ByteArray, start: Int): Pair<String, Int>? {
        val name = StringBuilder()
        var at = start
        var end = -1
        var jumps = 0
        while (true) {
            if (at >= data.size) return null
            val length = data[at].toInt() and 0xFF
            when {
                length == 0 -> return name.toString() to (if (end >= 0) end else at + 1)
                length and 0xC0 == 0xC0 -> {
                    if (at + 1 >= data.size || ++jumps > 10) return null
                    if (end < 0) end = at + 2
                    at = u16(data, at) and 0x3FFF
                }
                length > 63 || at + 1 + length > data.size || name.length + length > 254 -> return null
                else -> {
                    if (name.isNotEmpty()) name.append('.')
                    for (i in at + 1..at + length) name.append((data[i].toInt() and 0xFF).toChar().lowercaseChar())
                    at += length + 1
                }
            }
        }
    }

    private fun skipName(data: ByteArray, start: Int): Int? = readName(data, start)?.second

    private fun u16(data: ByteArray, at: Int) = ((data[at].toInt() and 0xFF) shl 8) or (data[at + 1].toInt() and 0xFF)

    private fun put16(data: ByteArray, at: Int, value: Int) {
        data[at] = (value shr 8).toByte()
        data[at + 1] = value.toByte()
    }

    private fun checksum(data: ByteArray, from: Int, to: Int, initial: Int): Int {
        var sum = initial
        var i = from
        while (i < to) {
            sum += if (i + 1 < to) u16(data, i) else (data[i].toInt() and 0xFF) shl 8
            i += 2
        }
        while (sum shr 16 != 0) sum = (sum and 0xFFFF) + (sum shr 16)
        return sum.inv() and 0xFFFF
    }
}
