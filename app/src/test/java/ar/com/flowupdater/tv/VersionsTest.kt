package ar.com.flowupdater.tv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionsTest {

    @Test
    fun unaVersionMayorEsMasNueva() {
        assertTrue(isNewerVersion("4.113.2", "4.107.3"))
        assertTrue(isNewerVersion("5.0.0", "4.113.2"))
    }

    @Test
    fun laMismaVersionNoEsMasNueva() {
        assertFalse(isNewerVersion("4.113.2", "4.113.2"))
        assertFalse(isNewerVersion("4.113", "4.113.0"))
    }

    @Test
    fun unaVersionMasViejaNoEsMasNueva() {
        // Una fuente atrasada respecto de lo instalado no tiene que ofrecer "actualizar".
        assertFalse(isNewerVersion("4.107.3", "4.113.2"))
    }

    @Test
    fun comparaPorNumeroNoPorTexto() {
        assertTrue(isNewerVersion("1.10", "1.9"))
        assertFalse(isNewerVersion("1.9", "1.10"))
    }
}
