package com.chico.dbinspector.util

object ReadOnlySqlValidator {
    // into: SELECT ... INTO cria tabela. merge: entra em WITH no Postgres 17.
    private val writeKeywordsRegex =
        Regex("\\b(insert|update|delete|drop|alter|truncate|create|grant|revoke|merge|into)\\b", RegexOption.IGNORE_CASE)

    /** Funcoes com efeito colateral, acesso a arquivo/rede ou que executam SQL vindo de texto. */
    val blockedFunctions = listOf(
        "nextval", "setval", "set_config", "pg_sleep\\w*", "pg_notify",
        "pg_terminate_backend", "pg_cancel_backend", "pg_reload_conf", "pg_rotate_logfile",
        "pg_switch_wal", "pg_create_restore_point", "pg_promote", "pg_backup_\\w+", "pg_start_backup",
        "pg_stop_backup", "pg_stat_reset\\w*", "pg_read_\\w+", "pg_ls_\\w+", "pg_stat_file", "pg_file_\\w+",
        "pg_\\w*advisory\\w*", "pg_\\w*replication\\w*", "pg_\\w*_slot\\w*", "pg_logical_\\w+",
        "pg_import_system_collations", "lo_\\w+", "loread", "lowrite", "dblink\\w*", "pg_background\\w*",
        "\\w*_to_xml\\w*", "\\w*_to_xmlschema", "ts_stat", "ts_rewrite"
    )

    // Palavra inteira no texto bruto, sem exigir "(": comentario entre o nome e o parentese nao escapa.
    // Falso positivo dentro de texto e aceito (nenhum SQL gravado usa esses nomes).
    private val blockedFunctionRegex =
        Regex("\\b(${blockedFunctions.joinToString("|")})\\b", RegexOption.IGNORE_CASE)

    /** U&"\006Co_export" soletra um nome por escape e escaparia da lista acima. */
    private val unicodeEscapeRegex = Regex("\\bU&['\"]", RegexOption.IGNORE_CASE)

    fun validate(queryTemplate: String): String? {
        val query = queryTemplate.trim().removeSuffix(";").trim()
        if (query.isBlank()) return "SQL nao pode ser vazia"
        if (query.contains(";")) return "SQL deve conter apenas uma consulta"

        val startsLikeSelect = query.startsWith("select", ignoreCase = true) ||
            query.startsWith("with", ignoreCase = true)
        if (!startsLikeSelect) return "SQL deve comecar com SELECT ou WITH"

        if (writeKeywordsRegex.containsMatchIn(query)) return "SQL deve ser somente leitura"
        if (unicodeEscapeRegex.containsMatchIn(query)) return "SQL nao pode usar U&'...' nem U&\"...\""
        blockedFunctionRegex.find(query)?.let {
            return "A funcao '${it.value}' nao e permitida: tem efeito colateral, le ou grava arquivo, ou executa SQL de texto"
        }
        return null
    }

    fun requireReadOnly(queryTemplate: String) {
        val error = validate(queryTemplate)
        require(error == null) { error ?: "SQL invalida" }
    }
}
