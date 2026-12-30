package io.github.thewisekd.phopencode.di

import io.github.thewisekd.phopencode.feature.settings.logic.contract.AppLockAuthentication
import io.github.thewisekd.phopencode.lock.AndroidPrompt
import io.github.thewisekd.phopencode.lock.BiometricAuthenticator
import io.github.thewisekd.phopencode.lock.PromptFactory
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.bind
import org.koin.dsl.module

internal val appLockModule = module {
    single { BiometricAuthenticator(androidContext(), get()) } bind AppLockAuthentication::class
    single<PromptFactory> { AndroidPrompt }
}
