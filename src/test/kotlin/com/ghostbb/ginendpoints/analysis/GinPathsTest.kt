package com.ghostbb.ginendpoints.analysis

import org.junit.Assert.assertEquals
import org.junit.Test

class GinPathsTest {
    @Test
    fun joinMatchesGin() {
        assertEquals("/", GinPaths.join("/", ""))
        assertEquals("/api", GinPaths.join("/", "api"))
        assertEquals("/api", GinPaths.join("/", "/api"))
        assertEquals("/api/v1", GinPaths.join("/api", "/v1"))
        assertEquals("/api/v1", GinPaths.join("/api/", "v1"))
        assertEquals("/api/users/", GinPaths.join("/api", "/users/"))
        assertEquals("/api/users", GinPaths.join("/api/users", ""))
        assertEquals("/api/users/:id", GinPaths.join("/api/users", "/:id"))
        assertEquals("/assets/*filepath", GinPaths.join("/assets", "/*filepath"))
        assertEquals("/a/c", GinPaths.join("/a/b", "../c"))
        assertEquals("/{?}/users", GinPaths.join("/{?}", "/users"))
    }

    @Test
    fun joinAllMatchesPathJoin() {
        assertEquals("a/b", GinPaths.joinAll(listOf("a", "", "b")))
        assertEquals("/a/b", GinPaths.joinAll(listOf("/a/", "/b/")))
        assertEquals("", GinPaths.joinAll(listOf("", "")))
    }

    @Test
    fun clean() {
        assertEquals("/", GinPaths.clean("/"))
        assertEquals("/", GinPaths.clean("//"))
        assertEquals("/a/b", GinPaths.clean("/a//b/./"))
        assertEquals(".", GinPaths.clean(""))
    }
}
