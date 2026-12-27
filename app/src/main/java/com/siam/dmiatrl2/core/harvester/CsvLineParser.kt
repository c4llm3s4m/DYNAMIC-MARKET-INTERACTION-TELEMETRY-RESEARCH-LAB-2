package com.siam.dmiatrl2.core.harvester

/**
 * Standalone RFC-4180 single-line CSV parser extracted from the retired
 * `StreamingMlHarvestImporter` so outcome/trajectory parsing and tests retain
 * quote-safe CSV tokenization without any ML Harvest dependency.
 */
object CsvLineParser {
    /** RFC 4180 single-line CSV parser preserving empty cells and escaped quotes. */
    fun parseCsvLine(line: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                ch == '"' -> {
                    if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                        cur.append('"')
                        i++
                    } else {
                        inQuotes = !inQuotes
                    }
                }
                ch == ',' && !inQuotes -> {
                    out.add(cur.toString())
                    cur.setLength(0)
                }
                else -> cur.append(ch)
            }
            i++
        }
        out.add(cur.toString())
        return out
    }
}
