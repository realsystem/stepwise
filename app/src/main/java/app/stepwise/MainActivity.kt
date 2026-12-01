package app.stepwise

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.activity.enableEdgeToEdge
import app.stepwise.ui.AppViewModel
import app.stepwise.ui.MainApp
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val appViewModel: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { MainApp(appViewModel) }
    }

    override fun onStart() {
        super.onStart()
        appViewModel.onStart()
    }

    override fun onStop() {
        appViewModel.onStop()
        super.onStop()
    }
}
