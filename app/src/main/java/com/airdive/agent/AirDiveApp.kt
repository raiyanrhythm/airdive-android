package com.airdive.agent

import android.app.Application
import com.airdive.agent.agent.AgentRuntime
import com.airdive.agent.data.SettingsRepository

class AirDiveApp : Application() {

    lateinit var settingsRepository: SettingsRepository
        private set

    lateinit var runtime: AgentRuntime
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        settingsRepository = SettingsRepository(this)
        runtime = AgentRuntime(this, settingsRepository)
    }

    companion object {
        lateinit var instance: AirDiveApp
            private set
    }
}
