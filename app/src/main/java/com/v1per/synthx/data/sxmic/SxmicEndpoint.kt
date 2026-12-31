package com.v1per.synthx.data.sxmic

/** Where the PC's sync listener answers: an IPv4 literal (never a name, so nothing is looked up) and a port. */
data class SxmicEndpoint(val host: String, val port: Int) {
    /** `host:port`, as the PC page shows it. */
    val display: String get() = "$host:$port"

    /** This phone itself. */
    val isLoopback: Boolean get() = host.startsWith("127.")

    companion object {
        const val DEFAULT_PORT = 8713
        private const val MAX_PORT = 65_535
        private const val OCTET_MAX = 255
        private const val OCTETS = 4

        /**
         * Parses `host` or `host:port` as typed. The host must be a dotted IPv4 address in 10/8, 172.16/12,
         * 192.168/16 (the ranges the PC offers) or 127/8 (loopback, which the PC also accepts); the port defaults
         * to [DEFAULT_PORT]. Surrounding white space is ignored. Null for anything else.
         */
        fun parse(typed: String): SxmicEndpoint? {
            val text = typed.trim()
            val parts = text.split(':')
            if (parts.size > 2) return null
            val octets = parseIpv4(parts[0]) ?: return null
            if (!isAllowed(octets)) return null
            val port = if (parts.size == 2) parsePort(parts[1]) ?: return null else DEFAULT_PORT
            return SxmicEndpoint(octets.joinToString("."), port)
        }

        private fun parseIpv4(text: String): List<Int>? {
            val pieces = text.split('.')
            if (pieces.size != OCTETS) return null
            return pieces.map { piece ->
                if (piece.isEmpty() || piece.length > 3 || !piece.all { it in '0'..'9' }) return null
                if (piece.length > 1 && piece[0] == '0') return null
                piece.toInt().takeIf { it <= OCTET_MAX } ?: return null
            }
        }

        private fun parsePort(text: String): Int? {
            if (text.isEmpty() || text.length > 5 || !text.all { it in '0'..'9' }) return null
            return text.toInt().takeIf { it in 1..MAX_PORT }
        }

        private fun isAllowed(octets: List<Int>): Boolean {
            val (a, b) = octets
            return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || a == 127
        }
    }
}
