package com.guardianshield.child.util

/** O que fazer com cada site. Sem nada do Android, como o DnsMessage. */
data class FilterRules(
    val enabled: Boolean,
    val blockAdult: Boolean,
    val safeSearch: Boolean,
    val youtubeRestricted: Boolean,
    val blockedDomains: Set<String>
) {
    /** Tem alguma coisa pra filtrar? Sem isso o filtro nem liga. */
    val active get() = enabled && (blockAdult || safeSearch || youtubeRestricted || blockedDomains.isNotEmpty())

    sealed class Decision {
        object Block : Decision()
        /** Responder com os endereços da versão segura do site. */
        data class Redirect(val host: String) : Decision()
        /** Perguntar normalmente: pro DNS que já esconde sites adultos, ou pro comum. */
        data class Resolve(val family: Boolean) : Decision()
    }

    fun decide(host: String): Decision {
        if (matches(host, blockedDomains) || matches(host, BYPASS)) return Decision.Block
        val youtube = host in YOUTUBE
        val safe = if (youtube) YOUTUBE_SAFE else safeHost(host)
        if (safe != null) {
            // O DNS familiar já força a busca segura sozinho; quem manda aqui é a escolha dos pais.
            return if (if (youtube) youtubeRestricted else safeSearch) Decision.Redirect(safe) else Decision.Resolve(family = false)
        }
        return Decision.Resolve(family = blockAdult)
    }

    private fun safeHost(host: String): String? = when {
        GOOGLE.matches(host) -> "forcesafesearch.google.com"
        host == "www.bing.com" || host == "bing.com" -> "strict.bing.com"
        host == "duckduckgo.com" || host == "www.duckduckgo.com" -> "safe.duckduckgo.com"
        else -> null
    }

    /** O domínio ou qualquer parte dele ("m.site.com" também cai em "site.com"). */
    private fun matches(host: String, domains: Set<String>): Boolean {
        if (domains.isEmpty()) return false
        var rest = host
        while (true) {
            if (rest in domains) return true
            val dot = rest.indexOf('.')
            if (dot < 0) return false
            rest = rest.substring(dot + 1)
        }
    }

    companion object {
        val OFF = FilterRules(enabled = false, blockAdult = false, safeSearch = false, youtubeRestricted = false, blockedDomains = emptySet())

        private val GOOGLE = Regex("(www\\.)?google\\.(com?\\.)?[a-z]{2,3}")
        private const val YOUTUBE_SAFE = "restrictmoderate.youtube.com"
        private val YOUTUBE = setOf(
            "www.youtube.com", "m.youtube.com", "youtubei.googleapis.com", "youtube.googleapis.com", "www.youtube-nocookie.com"
        )

        /** "DNS seguro" dos navegadores, que passaria por fora do filtro. O primeiro é o aviso
         * padrão que faz o Firefox desligar o dele sozinho. */
        private val BYPASS = setOf(
            "use-application-dns.net", "dns.google", "dns.google.com", "cloudflare-dns.com", "one.one.one.one",
            "dns.quad9.net", "doh.opendns.com", "dns.nextdns.io", "dns.adguard.com", "dns.adguard-dns.com",
            "doh.cleanbrowsing.org", "dns.mullvad.net"
        )
    }
}
