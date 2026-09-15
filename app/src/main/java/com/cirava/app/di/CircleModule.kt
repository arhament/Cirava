package com.cirava.app.di

import com.cirava.app.data.circle.LocalCircleRepository
import com.cirava.app.domain.circle.CircleRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
abstract class CircleModule {

    /** Local in-memory storage until a backend exists. See LocalCircleRepository. */
    @Binds
    abstract fun bindCircleRepository(impl: LocalCircleRepository): CircleRepository
}
