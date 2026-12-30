package io.github.thewisekd.phopencode.lock

import io.github.thewisekd.phopencode.core.storage_api.AppSettings
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

class AppLockControllerTest {
    private var now = 7L
    private val lock = AppLockController { now }
    private val enabled = AppSettings(appLockEnabled = true)

    @Test
    fun `the first real read is required even for an authentication success`() {
        lock.resume()
        lock.result(enabled, true)
        assertTrue(lock.covered)
        assertFalse(lock.needsAuthentication)
        lock.update(enabled)
        assertTrue(lock.needsAuthentication)
        lock.result(enabled, false)
        assertTrue(lock.covered)
        lock.result(enabled, true)
        assertFalse(lock.covered)
        lock.update(enabled.copy(guideSeen = true))
        assertFalse(lock.covered)
    }

    @Test
    fun `cover immediately in background even with grace and check monotonic time on return`() {
        val policy = enabled.copy(appLockGraceSeconds = 60)
        lock.update(policy)
        lock.resume()
        lock.result(policy, true)
        lock.stop(changingConfigurations = false)
        assertTrue(lock.covered)
        now += 59_999
        lock.resume()
        assertFalse(lock.covered)
        lock.stop(changingConfigurations = false)
        now += 60_000
        lock.resume()
        assertTrue(lock.needsAuthentication)
    }

    @Test
    fun `enabling protects the next return but not a rotation`() {
        lock.resume()
        lock.update(AppSettings())
        lock.update(enabled)
        lock.stop(changingConfigurations = true)
        now += 600_000
        lock.resume()
        assertFalse(lock.covered)
        lock.stop(changingConfigurations = false)
        lock.resume()
        assertTrue(lock.covered)
        lock.update(AppSettings())
        assertFalse(lock.covered)
    }

    @Test
    fun `only the confirming task can carry its local disable through re-enable`() {
        val other = AppLockController { now }
        for (task in listOf(lock, other)) {
            task.update(enabled)
            task.resume()
            task.result(enabled, true)
            task.stop(changingConfigurations = false)
            task.start()
        }
        assertTrue(lock.confirmDisable(enabled))
        val disabled = enabled.withNewAppLock(false, 0)
        for (task in listOf(lock, other)) {
            task.resume()
            assertTrue(task.covered)
            task.update(disabled)
            task.update(disabled.withNewAppLock(true, 0))
        }
        assertFalse(lock.covered)
        assertTrue(other.covered)
    }

    @Test
    fun `a stale disable result or another stop cannot carry authorization into a new policy`() {
        lock.update(enabled)
        lock.resume()
        lock.result(enabled, true)
        lock.stop(changingConfigurations = false)
        assertFalse(lock.confirmDisable(enabled))
        lock.start()
        val changed = enabled.withNewAppLock(true, 0)
        lock.update(changed)
        assertFalse(lock.confirmDisable(enabled))
        lock.resume()
        assertTrue(lock.covered)
        lock.result(changed, true)
        assertTrue(lock.confirmDisable(changed))
        lock.stop(changingConfigurations = false)
        lock.resume()
        val disabled = changed.withNewAppLock(false, 0)
        lock.update(disabled)
        lock.update(disabled.withNewAppLock(true, 0))
        assertTrue(lock.covered)
    }

    @Test
    fun `a started credential cannot survive a policy replacement before resume`() {
        lock.update(enabled)
        lock.resume()
        lock.stop(changingConfigurations = false)
        lock.start()
        lock.result(enabled, true)
        lock.update(enabled.withNewAppLock(true, 0))
        lock.resume()
        assertTrue(lock.needsAuthentication)
    }

    @Test
    fun `a success while stopped cannot unlock a return after grace`() {
        val policy = enabled.copy(appLockGraceSeconds = 60)
        lock.update(policy)
        lock.resume()
        lock.stop(changingConfigurations = false)
        lock.result(policy, true)
        assertTrue(lock.covered)
        now += 600_000
        lock.start()
        lock.resume()
        assertTrue(lock.needsAuthentication)
        assertTrue(lock.covered)
    }

    @Test
    fun `a credential activity result before resume is consumed on return but cannot authorize a later return`() {
        lock.update(enabled)
        lock.resume()
        lock.stop(changingConfigurations = false)
        now += 600_000
        lock.start()
        lock.result(enabled, true)
        assertTrue(lock.covered)
        lock.resume()
        assertFalse(lock.covered)
        lock.stop(changingConfigurations = false)
        lock.resume()
        assertTrue(lock.covered)
    }
}
