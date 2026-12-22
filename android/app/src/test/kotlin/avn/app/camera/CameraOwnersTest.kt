package avn.app.camera

import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class CameraOwnersTest {
    @Test
    fun rotationAndThermalPausePreserveServiceUntilStop() {
        val owners = CameraOwners<Any>()
        val first = Any()
        val next = Any()
        val service = Any()
        owners.add(first, true)
        owners.add(service, false)
        owners.add(next, true)
        owners.remove(first)
        assertSame(service, owners.active(false))
        assertNull(owners.active(true))
        assertSame(service, owners.active(false))
        owners.remove(service)
        assertSame(next, owners.active(false))
        owners.remove(next)
        assertNull(owners.active(false))
    }
}
