package io.github.davidpp.twopassdictation.app

import io.github.davidpp.twopassdictation.Heard
import io.github.davidpp.twopassdictation.Preview
import io.github.davidpp.twopassdictation.PreviewIssue
import org.junit.Test

class TakeTextTest {
    @Test fun failedPreviewLeavesVisibleWordsButNoFinal() {
        val text = TakeText(hasModel = false)
        text.heard(Heard.Partial("first phrase"))
        check(!text.complete && text.finalText == null)
        text.heard(Heard.Failed)
        check(text.complete && text.finalText == null)
        check(text.previewIncomplete && text.source == Preview.Words("first phrase"))
    }

    @Test fun failedRetryKeepsTheLastRefinementWithoutFinalizing() {
        val text = TakeText(hasModel = true)
        text.heard(Heard.Failed)
        text.refinement("first phrase", final = false)
        check(!text.complete)
        text.modelFailed()
        check(text.complete && text.finalText == null)
        check(text.refined == "first phrase")
    }

    @Test fun neitherPartialIsPromotedWhenBothEnginesFail() {
        val text = TakeText(hasModel = true)
        text.heard(Heard.Partial("first phrase"))
        text.refinement("First", final = false)
        text.heard(Heard.Failed)
        check(!text.complete)
        text.modelFailed()
        check(text.complete && text.finalText == null)
        check(text.refined == "First" && text.source == Preview.Words("first phrase"))
    }

    @Test fun failedModelCannotPromoteAnUnsettledOrMismatchedPreview() {
        val text = TakeText(hasModel = true)
        text.heard(Heard.Partial("first phrase"))
        text.modelFailed()
        check(!text.complete && text.finalText == null)
        text.issue = PreviewIssue.LanguageMismatch
        text.heard(Heard.Final("wrong language"))
        check(text.complete && text.finalText == null)
    }

    @Test fun completePreviewIsEligibleOnlyWhenTheModelCannotFinish() {
        val text = TakeText(hasModel = true)
        text.heard(Heard.Final("whole take"))
        check(!text.complete && text.finalText == null)
        text.modelFailed()
        check(text.complete && text.finalText == "whole take")
    }

    @Test fun successfulSilenceIsNotFailure() {
        val plain = TakeText(hasModel = false)
        plain.heard(Heard.Final(""))
        check(plain.complete && plain.finalText == "")

        val text = TakeText(hasModel = true)
        text.heard(Heard.Partial("first phrase"))
        text.refinement("", final = true)
        check(text.complete && text.finalText == "")
    }
}
