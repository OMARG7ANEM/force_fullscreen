package com.fullstage.tablet

import android.app.Application
import com.fullstage.tablet.data.ProfileRepository
import com.fullstage.tablet.engine.ForceController
import com.fullstage.tablet.engine.OverlayEngine
import com.fullstage.tablet.engine.ShizukuEngine

class FullStageApp : Application() {

    lateinit var repository: ProfileRepository
        private set

    lateinit var shizukuEngine: ShizukuEngine
        private set

    lateinit var overlayEngine: OverlayEngine
        private set

    lateinit var forceController: ForceController
        private set

    override fun onCreate() {
        super.onCreate()
        repository = ProfileRepository(this)
        shizukuEngine = ShizukuEngine(this).also { it.init() }
        overlayEngine = OverlayEngine(this)
        forceController = ForceController(
            context = this,
            repository = repository,
            shizukuEngine = shizukuEngine,
            overlayEngine = overlayEngine
        )
    }

    override fun onTerminate() {
        forceController.restoreNormalState()
        shizukuEngine.release()
        super.onTerminate()
    }
}
