package io.craftpanel.agent.docker

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class ImagePullsTest :
    FunSpec({

        context("withDefaultTag") {

            test("appends latest to an untagged reference") {
                withDefaultTag("alpine") shouldBe "alpine:latest"
            }

            test("keeps an explicit tag") {
                withDefaultTag("alpine:3.20") shouldBe "alpine:3.20"
            }

            test("does not mistake a registry port for a tag") {
                withDefaultTag("registry.example.com:5000/team/app") shouldBe "registry.example.com:5000/team/app:latest"
            }

            test("keeps a digest reference untouched") {
                withDefaultTag("alpine@sha256:881fc932939e") shouldBe "alpine@sha256:881fc932939e"
            }

            test("leaves a tagged reference with a registry port untouched") {
                withDefaultTag("registry.example.com:5000/team/app:1.2.3") shouldBe "registry.example.com:5000/team/app:1.2.3"
            }
        }
    })
