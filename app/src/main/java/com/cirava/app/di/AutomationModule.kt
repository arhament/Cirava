package com.cirava.app.di

import com.cirava.app.data.automation.BackendAutomationGateway
import com.cirava.app.data.automation.BackendDeviceFactGateway
import com.cirava.app.data.automation.DeviceFactGateway
import com.cirava.app.data.automation.NoDeviceFactGateway
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.automation.AutomationGateway
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.util.Optional
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AutomationModule {

    /**
     * The real gateway wherever a backend address is configured, and **nothing at all** otherwise
     * (docs/adr/0046).
     *
     * There is no device-local stand-in, and unlike messaging and safety there is no local store
     * either. That is not an omission to be filled in later — it is what automation is. A rule about
     * a circle has to be evaluated somewhere both people's phones are not, and a phone-only
     * imitation would let the app show a rule as "on" while nothing could ever fire it. With no
     * address the screen says automation needs an account service and says why, which is a worse
     * experience and an honest one.
     *
     * Rules are also not content somebody would lose. They are settings, so there is nothing to keep
     * offline for its own sake; what *is* kept is the pending state of a write, which the view model
     * shows as "Waiting to sync" rather than "Saved" (§52).
     */
    @Provides
    @Singleton
    fun provideAutomationGateway(session: SessionAccess): Optional<AutomationGateway> =
        Optional.ofNullable(BackendAddress.configured()?.let { BackendAutomationGateway(it, session) })

    /**
     * Where this phone's own observations go.
     *
     * `NoDeviceFactGateway` with no address, for the same reason as above and with one extra
     * consequence worth stating: the device still *evaluates* its geofences and classifies its
     * activity, and the facts simply go nowhere. That is deliberate. The evaluation is also what a
     * local surface would read to say "you are at home", so switching it off with the backend would
     * remove a device-only capability to punish a missing server.
     */
    @Provides
    @Singleton
    fun provideDeviceFactGateway(session: SessionAccess): DeviceFactGateway =
        BackendAddress.configured()?.let { BackendDeviceFactGateway(it, session) } ?: NoDeviceFactGateway
}
