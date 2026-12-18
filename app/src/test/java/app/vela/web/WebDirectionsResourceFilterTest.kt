package app.vela.web

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebDirectionsResourceFilterTest {
    @Test
    fun `blocks tiles, imagery, fonts and stylesheets in hidden transit view`() {
        assertTrue(WebDirectionsResourceFilter.shouldBlock("www.google.com", "/maps/vt/pb=123", isMainFrame = false))
        assertTrue(WebDirectionsResourceFilter.shouldBlock("khms0.googleapis.com", "/kh", isMainFrame = false))
        assertTrue(WebDirectionsResourceFilter.shouldBlock("lh3.googleusercontent.com", "/p/AF1Qip", isMainFrame = false))
        assertTrue(WebDirectionsResourceFilter.shouldBlock("fonts.gstatic.com", "/s/roboto/v30/font.woff2", isMainFrame = false))
        assertTrue(WebDirectionsResourceFilter.shouldBlock("maps.gstatic.com", "/tactile/directions/icon.png", isMainFrame = false))
        assertTrue(WebDirectionsResourceFilter.shouldBlock("www.gstatic.com", "/maps/style.css", isMainFrame = false))
    }

    @Test
    fun `allows main document, scripts and Google Maps RPCs`() {
        assertFalse(WebDirectionsResourceFilter.shouldBlock("www.google.com", "/maps/dir/52.5,13.3/52.5,13.4/data=!4m2!4m1!3e3", isMainFrame = true))
        assertFalse(WebDirectionsResourceFilter.shouldBlock("www.google.com", "/maps/preview/directions", isMainFrame = false))
        assertFalse(WebDirectionsResourceFilter.shouldBlock("www.gstatic.com", "/_/mss/boq-geo/_/js/k=boq.Maps.en/m=base", isMainFrame = false))
        assertFalse(WebDirectionsResourceFilter.shouldBlock("www.google.com", "/maps/rpc/directions", isMainFrame = false))
    }
}
