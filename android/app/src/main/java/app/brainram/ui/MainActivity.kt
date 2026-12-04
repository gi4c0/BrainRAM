package app.brainram.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.brainram.graph

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels {
        viewModelFactory { initializer { AppViewModel(applicationContext.graph) } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) openItemFrom(intent)
        setContent {
            BrainRamTheme {
                App(vm)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openItemFrom(intent)
    }

    /** A tapped reminder notification opens its item. */
    private fun openItemFrom(intent: Intent) {
        intent.getStringExtra(EXTRA_ITEM)?.let { vm.selected.value = it }
    }

    companion object {
        const val EXTRA_ITEM = "item"
    }
}
