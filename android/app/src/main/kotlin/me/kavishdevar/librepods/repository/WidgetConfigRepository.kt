package me.kavishdevar.librepods.repository

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.database.widget.WidgetConfigDao
import me.kavishdevar.librepods.database.widget.WidgetConfigEntity

class WidgetConfigRepository(
    private val widgetConfigDao: WidgetConfigDao
) {
    private val _widgetConfigs = MutableStateFlow<List<WidgetConfigEntity>>(emptyList())
    val widgetConfigs: StateFlow<List<WidgetConfigEntity>> = _widgetConfigs.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var editedWhileLoading: MutableSet<Int>? = mutableSetOf()
    private var lastWrite: Job? = null

    init {
        scope.launch {
            val saved = widgetConfigDao.getAll()
            synchronized(this@WidgetConfigRepository) {
                // A launcher can remove or reconfigure a widget before the first read finishes.
                val edited = editedWhileLoading.orEmpty()
                editedWhileLoading = null
                _widgetConfigs.value += saved.filterNot { it.appWidgetId in edited }
            }
        }
    }

    fun removeWidgets(ids: IntArray) {
        update(ids.toList(), null)
    }

    fun setWidgetConfig(widgetConfig: WidgetConfigEntity) {
        update(listOf(widgetConfig.appWidgetId), widgetConfig)
    }

    @Synchronized
    private fun update(ids: List<Int>, config: WidgetConfigEntity?) {
        editedWhileLoading?.addAll(ids)
        val previous = lastWrite
        lastWrite = scope.launch {
            previous?.join()
            if (config == null) widgetConfigDao.delete(ids) else widgetConfigDao.upsert(config)
        }

        val remaining = _widgetConfigs.value.filterNot { it.appWidgetId in ids }
        _widgetConfigs.value = if (config == null) remaining else remaining + config
    }
}
