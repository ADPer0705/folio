package io.github.localfiles.app

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import io.github.localfiles.app.core.storage.StoragePermissionHelper
import io.github.localfiles.app.ui.LocalFilesApp
import io.github.localfiles.app.ui.theme.LocalFilesTheme

class MainActivity : ComponentActivity() {

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* Permissions applied on next resume / scan */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val container = (application as LocalFilesApplication).container
            ?: AppContainer(this)

        setContent {
            LocalFilesTheme {
                LocalFilesApp(
                    container = container,
                    onRequestPermissions = {
                        permissionLauncher.launch(StoragePermissionHelper.requiredRuntimePermissions())
                    },
                    onRequestAllFilesAccess = {
                        try {
                            startActivity(StoragePermissionHelper.createAllFilesAccessIntent(this))
                        } catch (_: Exception) {
                            runCatching {
                                startActivity(StoragePermissionHelper.createAllFilesFallbackIntent())
                            }
                        }
                    },
                    onVaultVisibilityChanged = { visible ->
                        if (visible) {
                            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                        } else {
                            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                        }
                    }
                )
            }
        }
    }
}
