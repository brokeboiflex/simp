package com.anytech.simp.core;
import org.junit.Test;
import static org.junit.Assert.*;
/** Cases from spec/core/transport.md, "Setup link". */
public class SetupLinkTest {
    @Test public void tokenLinkCarriesThePercentEncodedApiBase() {
        SetupLink link = SetupLink.parse("simp://setup?url=https%3A%2F%2Fgw.example%2Fapi%2Fv1%2Fsender%2F&token=tok_123");
        assertEquals("https://gw.example/api/v1/sender/", link.url);
        assertEquals("tok_123", link.token);
        assertNull(link.deviceId);
    }
    @Test public void deviceLinkAttachesAnExistingDevice() {
        SetupLink link = SetupLink.parse("simp://setup?url=http%3A%2F%2F10.0.2.2%3A3000%2F&device=7f1c2d3e-0000-4000-8000-000000000001&key=sk%2Bkey%3D");
        assertEquals("http://10.0.2.2:3000/", link.url);
        assertEquals("7f1c2d3e-0000-4000-8000-000000000001", link.deviceId);
        assertEquals("sk+key=", link.apiKey);
        assertNull(link.token);
    }
    @Test public void readsTheLinksSimpEnrollAndRegisterPrint() {
        SetupLink enrolled = SetupLink.parse("simp://setup?url=http%3A%2F%2F127.0.0.1%3A60638%2F&token=FmtrukP32-N9PJBT85Yd6CcjNLdgTc8a-9qDG5xDuJM");
        assertEquals("http://127.0.0.1:60638/", enrolled.url);
        assertEquals("FmtrukP32-N9PJBT85Yd6CcjNLdgTc8a-9qDG5xDuJM", enrolled.token);
        SetupLink registered = SetupLink.parse("simp://setup?url=http%3A%2F%2F127.0.0.1%3A60638%2F&device=15bdfe06-d6b4-4f18-a51a-b90ca5789006&key=sk_0MzDiNQnqj4PFqNSsc9REy1eApzTQxCH");
        assertEquals("15bdfe06-d6b4-4f18-a51a-b90ca5789006", registered.deviceId);
        assertEquals("sk_0MzDiNQnqj4PFqNSsc9REy1eApzTQxCH", registered.apiKey);
    }
    @Test public void plusIsALiteralPlus() {
        assertEquals("a+b c", SetupLink.parse("simp://setup?token=a+b%20c").token);
    }
    @Test public void linkWithoutUrlKeepsTheConfiguredServer() {
        assertNull(SetupLink.parse("simp://setup?token=abc").url);
    }
    @Test public void unknownParametersAreIgnored() {
        assertEquals("abc", SetupLink.parse("SIMP://setup?v=2&token=abc&label=Front%20desk").token);
    }
    @Test public void bareEnrollmentTokenFromAnOlderQrCode() {
        SetupLink link = SetupLink.parse("  Zm9vYmFy_token-1 \n");
        assertEquals("Zm9vYmFy_token-1", link.token);
        assertNull(link.url);
    }
    @Test public void rejectsCodesThatAreNotSetupLinks() {
        String[] invalid = {
            "", "https://gw.example/enroll?token=abc", "two words",
            "simp://setup", "simp://setup?url=https%3A%2F%2Fgw.example%2F",
            "simp://setup?device=d", "simp://setup?key=k",
            "simp://setup?token=t&device=d&key=k",
            "simp://setup?url=ftp%3A%2F%2Fgw.example%2F&token=t",
            "simp://other?token=t", "simp://setupx?token=t",
        };
        for (String code : invalid) {
            try { SetupLink.parse(code); fail("accepted " + code); }
            catch (IllegalArgumentException expected) { /* rejected */ }
        }
    }
}
