package box.dicts.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import box.dicts.app.data.MainViewModel
import box.dicts.app.data.ThemeStore
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val themeStore by lazy { ThemeStore(applicationContext) }
    private val taskApplication get() = application as DictApplication
    private val appViewModel: MainViewModel by lazy {
        ViewModelProvider(taskApplication, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return MainViewModel(applicationContext, themeStore, taskApplication.backgroundTasks) as T
            }
        })[MainViewModel::class.java]
    }

    private val cloudViewModel: box.dicts.app.data.cloud.CloudViewModel by lazy {
        ViewModelProvider(taskApplication, object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                box.dicts.app.data.cloud.CloudViewModel(applicationContext, taskApplication.backgroundTasks) as T
        })[box.dicts.app.data.cloud.CloudViewModel::class.java]
    }

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        taskApplication.attachActivity()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                taskApplication.backgroundTasks.running.collect { active ->
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        active && !taskApplication.backgroundTasks.notificationPermissionRequested &&
                        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        taskApplication.backgroundTasks.notificationPermissionRequested = true
                        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
            }
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        openNotificationDestination(intent)
        setContent {
            DictApp(appViewModel, cloudViewModel)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openNotificationDestination(intent)
    }

    private fun openNotificationDestination(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_UPLOAD_OPTIONS, false) != true) return
        intent.removeExtra(EXTRA_OPEN_UPLOAD_OPTIONS)
        appViewModel.selectTab(3)
        cloudViewModel.openUploadOptions()
    }

    companion object {
        const val EXTRA_OPEN_UPLOAD_OPTIONS = "box.dicts.app.extra.OPEN_UPLOAD_OPTIONS"
    }

    override fun onDestroy() {
        taskApplication.detachActivity(isChangingConfigurations)
        super.onDestroy()
    }
}
