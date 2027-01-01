package com.localskydive.agent.ui

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.localskydive.agent.widget.AgentWidgetPolicy
import com.localskydive.agent.widget.AgentWidgetProvider
import com.localskydive.agent.widget.WidgetLibraryStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class WidgetPickActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val widgetId = intent?.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 0) ?: 0
        val result = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
        setResult(RESULT_CANCELED, result)
        if (widgetId !in AgentWidgetProvider.ids(this)) {
            finish()
            return
        }
        lifecycleScope.launch {
            val library = WidgetLibraryStore.get(applicationContext)
            val designs = withContext(Dispatchers.IO) { library.list() }
            if (isFinishing) return@launch
            if (designs.isEmpty()) {
                startActivity(Intent(this@WidgetPickActivity, WidgetDesignerActivity::class.java))
                finish()
                return@launch
            }
            AlertDialog.Builder(this@WidgetPickActivity)
                .setTitle("🧩 Which design should this widget show?")
                .setItems(designs.map { AgentWidgetPolicy.titleOf(it.spec) }.toTypedArray()) { _, i ->
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) { library.bind(widgetId, designs[i].id) }
                        AgentWidgetProvider.refresh(applicationContext, intArrayOf(widgetId))
                        setResult(RESULT_OK, result)
                        finish()
                    }
                }
                .setOnCancelListener { finish() }
                .show()
        }
    }
}
