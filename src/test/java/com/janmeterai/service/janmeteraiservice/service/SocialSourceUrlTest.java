package com.janmeterai.service.janmeteraiservice.service;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SocialSourceUrlTest {
    @Test void supportedAccountsResolveWithoutSearching(){
        assertEquals("handle",SocialSourceUrl.parse("YOUTUBE","https://www.youtube.com/@sample").kind());
        assertEquals("channel",SocialSourceUrl.parse("YOUTUBE","https://youtube.com/channel/UC123").kind());
        assertEquals("123",SocialSourceUrl.parse("FACEBOOK","https://facebook.com/profile.php?id=123").account());
        assertEquals("sample",SocialSourceUrl.parse("INSTAGRAM","https://instagram.com/sample/?hl=en").account());
        assertEquals("sample",SocialSourceUrl.parse("X","https://twitter.com/sample").account());
        assertEquals("NarendraModi",SocialSourceUrl.parse("YOUTUBE","youtube.com/@NarendraModi").account());
        assertEquals("narendramodi",SocialSourceUrl.parse("INSTAGRAM","instagram.com/narendramodi").account());
    }
    @Test void rejectsNonAccountAndUntrustedUrls(){
        for(String url:new String[]{"http://127.0.0.1/test","https://youtube.com.evil.org/@name","https://evil.org@youtube.com/@name","https://youtube.com:8443/@name","file:///secret","https://youtube.com/watch?v=abcd"})assertThrows(IllegalArgumentException.class,()->SocialSourceUrl.parse("YOUTUBE",url));
        assertThrows(IllegalArgumentException.class,()->SocialSourceUrl.parse("INSTAGRAM","https://instagram.com/p/123"));
        assertThrows(IllegalArgumentException.class,()->SocialSourceUrl.parse("X","https://x.com/sample/status/123"));
        for(String value:new String[]{"NA","N/A","none","-"})assertThrows(IllegalArgumentException.class,()->SocialSourceUrl.parse("YOUTUBE",value));
    }
    @Test void missingConfigurationStopsBeforeAnyExternalRequest(){
        var client=new SocialPlatformClient(new tools.jackson.databind.ObjectMapper(),new org.springframework.mock.env.MockEnvironment());
        var error=assertThrows(SocialPlatformClient.Unavailable.class,()->client.fetch(SocialSourceUrl.parse("YOUTUBE","https://youtube.com/@sample"),null));
        assertEquals("NEEDS_CONFIGURATION",error.status);
    }
}
