package dev.cubewhy.freefilemanager

import android.app.Application
import android.content.Context
import dev.cubewhy.freefilemanager.archive.ArchiveRegistry
import dev.cubewhy.freefilemanager.backend.BackendManager
import dev.cubewhy.freefilemanager.server.FileServerManager
import dev.cubewhy.freefilemanager.vfs.ArchiveVfsProvider
import dev.cubewhy.freefilemanager.vfs.AutoBackupPolicy
import dev.cubewhy.freefilemanager.vfs.LocalVfsProvider
import dev.cubewhy.freefilemanager.vfs.MountedStorageStore
import dev.cubewhy.freefilemanager.vfs.SafVfsProvider
import dev.cubewhy.freefilemanager.vfs.VfsManager
import dev.cubewhy.freefilemanager.vfs.remote.RemoteProtocolRegistry
import dev.cubewhy.freefilemanager.vfs.remote.RemoteStorageStore
import dev.cubewhy.freefilemanager.vfs.remote.RemoteVfsProvider
import dev.cubewhy.freefilemanager.vfs.remote.SshKnownHostsStore

class AppContainer(appContext: Context) {
    val backendManager = BackendManager(appContext)
    val archiveRegistry = ArchiveRegistry.createDefault(appContext.cacheDir)
    val remoteProtocolRegistry = RemoteProtocolRegistry.createDefault()
    val remoteStorageStore = RemoteStorageStore(appContext, remoteProtocolRegistry)
    val sshKnownHostsStore = SshKnownHostsStore(appContext)
    val remoteVfsProvider = RemoteVfsProvider(
        store = remoteStorageStore,
        registry = remoteProtocolRegistry,
        cacheDir = appContext.cacheDir
    ).apply {
        val settingsPrefs = appContext.getSharedPreferences("ffm_settings", Context.MODE_PRIVATE)
        remoteSearchEnabled = settingsPrefs.getBoolean("remote_search_enabled", true)
    }
    val mountedStorageStore = MountedStorageStore(appContext)
    val vfsManager = VfsManager().apply {
        val settingsPrefs = appContext.getSharedPreferences("ffm_settings", Context.MODE_PRIVATE)
        autoBackupPolicy = AutoBackupPolicy(
            enabled = settingsPrefs.getBoolean("auto_backup_on_save", false),
            includeRemote = settingsPrefs.getBoolean("auto_backup_on_remote", false)
        )
        register(LocalVfsProvider(backendManager))
        register(ArchiveVfsProvider(this, archiveRegistry, appContext.cacheDir))
        register(SafVfsProvider(appContext))
        register(remoteVfsProvider)
    }

    init {
        SshKnownHostsStore.attach(sshKnownHostsStore)
        FileServerManager.attachVfs(vfsManager)
    }
}

class FreeFileManagerApp : Application() {
    val container: AppContainer by lazy { AppContainer(applicationContext) }

    companion object {
        fun container(context: Context): AppContainer {
            return (context.applicationContext as FreeFileManagerApp).container
        }
    }
}