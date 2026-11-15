package com.commcrete.stardust.util

import androidx.arch.core.executor.ArchTaskExecutor
import androidx.arch.core.executor.TaskExecutor
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import com.commcrete.stardust.stardust.model.config.CarrierType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * getCarriers / observeCarriers. The regression: getCarriers used to set carrierList on every call,
 * so an observer of the list that called it re-fired itself without end on the main thread.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SendableCarriersTest {

    private val original = CarriersUtils.carrierList

    @Before
    fun setUp() {
        // LiveData asserts the main thread; the test thread stands in for it.
        ArchTaskExecutor.getInstance().setDelegate(object : TaskExecutor() {
            override fun executeOnDiskIO(runnable: Runnable) = runnable.run()
            override fun postToMainThread(runnable: Runnable) = runnable.run()
            override fun isMainThread() = true
        })
        Dispatchers.setMain(UnconfinedTestDispatcher())
        CarriersUtils.carrierList = MutableLiveData()
    }

    @After
    fun tearDown() {
        CarriersUtils.carrierList = original
        Dispatchers.resetMain()
        ArchTaskExecutor.getInstance().setDelegate(null)
    }

    private fun rds(count: Int) = List(count) { Carrier(index = it, type = CarrierType.HR) }

    @Test
    fun `getCarriers leaves RD4 out`() {
        CarriersUtils.carrierList.value = rds(4)
        assertEquals(listOf(0, 1, 2), CarriersUtils.sendableCarriers()?.map { it.index })
    }

    @Test
    fun `getCarriers is null before the first configuration`() {
        assertEquals(null, CarriersUtils.sendableCarriers())
    }

    @Test
    fun `getCarriers never sets the list, so its observers do not re-fire`() {
        CarriersUtils.carrierList.value = rds(3)
        var calls = 0
        val observer = Observer<List<Carrier>> { calls++ }
        CarriersUtils.carrierList.observeForever(observer)
        repeat(3) { CarriersUtils.sendableCarriers() }
        CarriersUtils.carrierList.removeObserver(observer)
        assertEquals("only the value present when observing began", 1, calls)
    }

    @Test
    fun `the stream starts empty before the first configuration`() = runTest {
        assertEquals(emptyList<Carrier>(), CarriersUtils.sendableCarriersFlow().first())
    }

    @Test
    fun `the stream starts with the current list when there is one`() = runTest {
        CarriersUtils.carrierList.value = rds(2)
        assertEquals(listOf(0, 1), CarriersUtils.sendableCarriersFlow().first().map { it.index })
    }

    @Test
    fun `the stream sends each new list, RD4 left out, and an equal list again`() = runTest {
        val seen = mutableListOf<List<Int>>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) {
            CarriersUtils.sendableCarriersFlow().collect { list -> seen += list.map { it.index } }
        }
        val list = rds(4)
        CarriersUtils.carrierList.value = list
        // An RD selection change edits the RDs in place and sets the same list again.
        CarriersUtils.carrierList.value = list
        CarriersUtils.carrierList.value = emptyList()
        collector.cancel()
        assertEquals(listOf(emptyList(), listOf(0, 1, 2), listOf(0, 1, 2), emptyList<Int>()), seen)
    }
}
