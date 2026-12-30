package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import com.example.data.db.AppDatabase
import com.example.data.db.IpRepository
import com.example.ui.MainAppScreen
import com.example.ui.MainViewModel
import com.example.ui.MainViewModelFactory
import com.example.ui.theme.MyApplicationTheme

class MainActivity : ComponentActivity() {

    private lateinit var viewModel: MainViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val crashFile = File(filesDir, "crash.log")
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                crashFile.writeText(sw.toString())
            } catch (e: Exception) {
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
        enableEdgeToEdge()

        val db = AppDatabase.getInstance(applicationContext)
        val repository = IpRepository(db.scannedIpDao(), db.scanHistoryDao(), db.cfDnsRuleDao())
        val prefs = getSharedPreferences("cf_scanner_prefs", android.content.Context.MODE_PRIVATE)
        val factory = MainViewModelFactory(repository, prefs, applicationContext)
        viewModel = ViewModelProvider(this, factory)[MainViewModel::class.java]

        setContent {
            MyApplicationTheme {
                var crashText by remember {
                    mutableStateOf(if (crashFile.exists()) crashFile.readText() else null)
                }
                if (crashText != null) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(16.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text("上次崩溃日志（截图发给开发者）", fontSize = 18.sp)
                        Button(onClick = {
                            crashFile.delete()
                            crashText = null
                        }) { Text("清除并进入应用") }
                        Text(crashText ?: "", fontSize = 12.sp)
                    }
                } else {
                    MainAppScreen(viewModel = viewModel)
                }
            }
        }
    }
}
