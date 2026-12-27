package fixture

import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.internal.MainDispatcherFactory

@OptIn(InternalCoroutinesApi::class)
class DispatcherFactory : MainDispatcherFactory {
    override val loadPriority = 5000
    override fun createDispatcher(allFactories: List<MainDispatcherFactory>) = Main
}
object Main : MainCoroutineDispatcher() {
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "fake-android-main").apply { isDaemon = true }
    }
    override val immediate get() = this
    override fun dispatch(context: CoroutineContext, block: Runnable) = worker.execute(block)
}
