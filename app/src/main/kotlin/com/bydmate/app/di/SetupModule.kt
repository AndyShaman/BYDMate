package com.bydmate.app.di

import com.bydmate.app.keypage.AndroidCarLanAddressSource
import com.bydmate.app.keypage.CarLanAddressSource
import com.bydmate.app.ui.setup.AndroidMicPermission
import com.bydmate.app.ui.setup.MicPermission
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class SetupModule {

    @Binds
    @Singleton
    abstract fun bindCarLanAddressSource(impl: AndroidCarLanAddressSource): CarLanAddressSource

    @Binds
    @Singleton
    abstract fun bindMicPermission(impl: AndroidMicPermission): MicPermission
}
