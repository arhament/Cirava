package com.cirava.app.testing

import com.cirava.app.data.circle.LocalCircleRepository
import com.cirava.app.domain.circle.service.CircleAuthorization
import com.cirava.app.domain.circle.service.CircleService
import com.cirava.app.domain.circle.service.InvitationService
import com.cirava.app.domain.circle.service.MembershipService
import com.cirava.app.domain.identity.IdentityRepository
import com.cirava.app.features.circles.CirclesViewModel
import java.time.Clock

/** The real circle stack — repository, services, ViewModel — wired by hand. */
object TestCircles {
    fun viewModel(identity: IdentityRepository, clock: Clock): CirclesViewModel {
        val repository = LocalCircleRepository()
        val authorization = CircleAuthorization(repository, clock)
        return CirclesViewModel(
            identity = identity,
            repository = repository,
            circles = CircleService(repository, authorization, clock),
            memberships = MembershipService(repository, authorization, clock),
            invitations = InvitationService(repository, authorization, clock),
            clock = clock
        )
    }
}
