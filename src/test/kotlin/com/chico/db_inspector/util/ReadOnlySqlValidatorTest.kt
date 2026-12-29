package com.chico.dbinspector.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ReadOnlySqlValidatorTest {

    @Test
    fun `validate should accept select and with`() {
        assertNull(ReadOnlySqlValidator.validate("SELECT * FROM animal"))
        assertNull(ReadOnlySqlValidator.validate("WITH t AS (SELECT 1) SELECT * FROM t"))
    }

    @Test
    fun `validate should reject non read only query`() {
        assertEquals(
            "SQL deve comecar com SELECT ou WITH",
            ReadOnlySqlValidator.validate("DELETE FROM animal WHERE id = 1")
        )
    }

    @Test
    fun `validate should reject multiple statements`() {
        assertEquals(
            "SQL deve conter apenas uma consulta",
            ReadOnlySqlValidator.validate("SELECT 1; SELECT 2")
        )
    }

    @Test
    fun `validate should reject select that writes files, runs sql from text or creates tables`() {
        listOf(
            "SELECT lo_export(lo_from_bytea(0, 'x'::bytea), '/tmp/p')",
            "SELECT pg_read_file('/etc/passwd')",
            "SELECT pg_catalog.lo_import('/etc/passwd')",
            "SELECT \"lo_export\"(1, '/tmp/p')",
            "SELECT lo_export/**/(1, '/tmp/p')",
            "SELECT lo_export -- x\n(1, '/tmp/p')",
            // o comentario esconde uma aspa: quem le so o codigo fora de texto pensaria que lo_export esta num texto
            "SELECT 1 -- '\n, lo_export(1, '/tmp/p') --'",
            "SELECT U&\"\\006Co_export\"(1, '/tmp/p')",
            "SELECT query_to_xml(chr(105) || 'nsert into t values (1) returning 1', true, false, '')",
            "SELECT ts_stat('select 1')",
            "SELECT * FROM dblink('host=x', 'select 1') AS t(a int)",
            "SELECT set_config('role', 'postgres', false)",
            "SELECT * INTO nova_tabela FROM animal",
            "WITH m AS (MERGE INTO t USING s ON true WHEN MATCHED THEN DO NOTHING RETURNING 1) SELECT * FROM m"
        ).forEach { sql -> assertNotNull(ReadOnlySqlValidator.validate(sql), sql) }
    }

    @Test
    fun `validate should keep accepting common read only functions`() {
        assertNull(ReadOnlySqlValidator.validate("SELECT lower(nome), coalesce(peso, 0), to_char(data, 'DD/MM') FROM animal"))
        assertNull(ReadOnlySqlValidator.validate("SELECT \"T0\".\"ItemCode\" FROM \"OITM\" \"T0\" -- comentario"))
    }
}
