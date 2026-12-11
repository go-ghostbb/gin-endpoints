package com.ghostbb.ginendpoints.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GinRouteMatcherTest {
    @Test
    fun parseMethodPrefix() {
        assertEquals(GinRouteMatcher.Query("POST", "/users"), GinRouteMatcher.parse("post /users"))
        assertEquals(GinRouteMatcher.Query("GET", ""), GinRouteMatcher.parse("GET"))
        assertEquals(GinRouteMatcher.Query(null, "getUser"), GinRouteMatcher.parse("getUser"))
        assertNull(GinRouteMatcher.parse("/users").method)
    }

    @Test
    fun concreteUrl() {
        assertTrue(GinRouteMatcher.matchesConcrete("/api/v1/users/:id", "/api/v1/users/42"))
        assertTrue(GinRouteMatcher.matchesConcrete("/assets/*filepath", "/assets/js/app.js"))
        assertTrue(GinRouteMatcher.matchesConcrete("/api/users/", "/api/users"))
        assertFalse(GinRouteMatcher.matchesConcrete("/api/v1/users/:id", "/api/v1/users"))
        assertFalse(GinRouteMatcher.matchesConcrete("/api/v1/users/:id", "/api/v1/users/42/x"))
        assertFalse(GinRouteMatcher.matchesConcrete("/api/v1/orders/:id", "/api/v1/users/42"))
    }
}
