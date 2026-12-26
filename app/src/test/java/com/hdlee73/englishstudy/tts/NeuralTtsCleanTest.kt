package com.hdlee73.englishstudy.tts

import org.junit.Assert.assertEquals
import org.junit.Test

class NeuralTtsCleanTest {
    @Test fun straightensQuotesAndDashes() {
        assertEquals("I'm sure \"it\" works, really.", NeuralTts.clean("I\u2019m sure \u201Cit\u201D works \u2014 really."))
    }

    @Test fun dropsMarkupAndBlanks() {
        assertEquals("She went to the , market.", NeuralTts.clean("She went to the ____ (market)."))
    }
}
