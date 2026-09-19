package com.cirava.app.testing

import com.cirava.app.data.circle.LocalCircleRepository
import com.cirava.app.data.location.LocalLocationShareRepository
import com.cirava.app.data.circle.CircleSyncSource
import com.cirava.app.domain.circle.service.CircleAuthorization
import com.cirava.app.domain.circle.service.LocalCircleCommands
import com.cirava.app.domain.circle.service.CircleService
import com.cirava.app.domain.circle.service.InvitationService
import com.cirava.app.domain.circle.service.MembershipService
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.domain.location.share.LocationSharingService
import com.cirava.app.features.circles.CirclesViewModel
import java.time.Clock

/** The real circle stack — repositories, services, ViewModel — wired by hand. */
object TestCircles {

    /** Everything a test may need to reach behind the screens. */
    class Stack(
        val repository: LocalCircleRepository,
        val grants: LocalLocationShareRepository,
        val circles: CircleService,
        val invitations: InvitationService,
        val members: MembershipService,
        val sharing: LocationSharingService,
        val viewModel: CirclesViewModel
    )

    fun stack(identity: IdentityRepository, clock: Clock, grants: LocalLocationShareRepository = LocalLocationShareRepository()): Stack {
        val repository = LocalCircleRepository()
        val authorization = CircleAuthorization(repository, clock)
        val circles = CircleService(repository, authorization, clock)
        val invitations = InvitationService(repository, authorization, clock)
        val members = MembershipService(repository, authorization, clock)
        val viewModel = CirclesViewModel(
            identity = identity,
            repository = repository,
            commands = LocalCircleCommands(circles, members, invitations),
            grants = grants,
            clock = clock,
            sync = CircleSyncSource.None
        )
        return Stack(repository, grants, circles, invitations, members, LocationSharingService(repository, grants, clock), viewModel)
    }

    fun viewModel(identity: IdentityRepository, clock: Clock): CirclesViewModel = stack(identity, clock).viewModel
}
