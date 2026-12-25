package io.craftpanel.master.auth

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class PermissionMatchingTest :
    FunSpec({

        test("wildcard * grants everything") {
            Permission.SERVER_VIEW.isGrantedBy("*") shouldBe true
        }

        test("prefix wildcard server.* grants server permissions") {
            Permission.SERVER_VIEW.isGrantedBy("server.*") shouldBe true
        }

        test("exact match grants the permission") {
            Permission.SERVER_VIEW.isGrantedBy(Permission.SERVER_VIEW.node) shouldBe true
        }

        test("non-matching permission is not granted") {
            Permission.SERVER_VIEW.isGrantedBy(Permission.SERVER_BACKUP.node) shouldBe false
        }

        test("unrelated wildcard prefix is not granted") {
            Permission.SERVER_VIEW.isGrantedBy("system.*") shouldBe false
        }
    })
