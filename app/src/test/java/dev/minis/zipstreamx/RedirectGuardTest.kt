package dev.minis.zipstreamx

import dev.minis.zipstreamx.RedirectGuard.Decision
import org.junit.Assert.assertEquals
import org.junit.Test

class RedirectGuardTest {

    @Test fun gestureCrossHostAllowed() {
        assertEquals(Decision.ALLOW, RedirectGuard.decide("news.example", "ads.example", hasGesture = true, inUserChain = false))
    }

    @Test fun redirectChainCrossHostAllowed() {
        // Tap started the chain; its JS/server hops (payment, CDN) may cross hosts.
        assertEquals(Decision.ALLOW, RedirectGuard.decide("shop.example", "pay.example", hasGesture = false, inUserChain = true))
    }

    @Test fun settledCrossHostPopUnderBlocked() {
        assertEquals(Decision.BLOCK, RedirectGuard.decide("news.example", "win.example", hasGesture = false, inUserChain = false))
    }

    @Test fun settledSameHostRefreshAllowed() {
        assertEquals(Decision.ALLOW, RedirectGuard.decide("news.example", "news.example", hasGesture = false, inUserChain = false))
        assertEquals(Decision.ALLOW, RedirectGuard.decide("www.news.example", "news.example", hasGesture = false, inUserChain = false))
    }

    @Test fun noCurrentPageAndNoGestureBlocked() {
        assertEquals(Decision.BLOCK, RedirectGuard.decide(null, "ads.example", hasGesture = false, inUserChain = false))
    }

    @Test fun subdomainCountsAsCrossHost() {
        assertEquals(Decision.BLOCK, RedirectGuard.decide("example", "cdn.example", hasGesture = false, inUserChain = false))
    }
}
