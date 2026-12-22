package io.jnkscli.core.model

import kotlin.test.Test
import kotlin.test.assertEquals

@Spec("RELEASE-03")
class BuildVersionTest {
    @Test
    fun `reads the generated version and never invents one`() {
        assertEquals("1.2.3", BuildVersion.read("version= 1.2.3 \n".byteInputStream()))
        assertEquals("unknown", BuildVersion.read("version=\n".byteInputStream()))
        assertEquals("unknown", BuildVersion.read("other=1\n".byteInputStream()))
        assertEquals("unknown", BuildVersion.read(null))
    }
}
