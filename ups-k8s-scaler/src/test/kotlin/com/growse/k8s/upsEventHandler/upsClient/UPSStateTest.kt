package com.growse.k8s.upsEventHandler.upsClient

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

internal class UPSStateTest :
    FunSpec({
      test("UPS State can parse valid state") {
        val input = "OL"
        Client.UPSStates.parse(input) shouldBe Client.UPSStates.OnLine
      }

      test("UPS State can parse valid state with extra bits") {
        val input = "OL SOMETHING ELSE"
        Client.UPSStates.parse(input) shouldBe Client.UPSStates.OnLine
      }

      mapOf(
              "OB" to Client.UPSStates.OnBattery,
              "OB DISCHRG" to Client.UPSStates.OnBattery,
              "LB" to Client.UPSStates.LowBattery,
              "OB LB" to Client.UPSStates.LowBattery,
              "LB OB" to Client.UPSStates.LowBattery,
              "OB DISCHRG LB" to Client.UPSStates.LowBattery,
              "ALARM OB LB" to Client.UPSStates.LowBattery,
              "FSD OB LB" to Client.UPSStates.LowBattery,
              "FSD OL" to Client.UPSStates.LowBattery,
              "OL CHRG LB" to Client.UPSStates.OnLine,
              "ALARM OL" to Client.UPSStates.OnLine,
              "NONSENSE" to null,
              "" to null,
          )
          .forEach { (input, expected) ->
            test("UPS status '$input' parses to $expected") {
              Client.UPSStates.parse(input) shouldBe expected
            }
          }
    })
