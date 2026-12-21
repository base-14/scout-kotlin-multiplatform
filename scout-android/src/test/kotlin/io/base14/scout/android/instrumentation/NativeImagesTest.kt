package io.base14.scout.android.instrumentation

import org.json.JSONArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class NativeImagesTest {
    @Test
    fun eachImageCarriesItsSizeAndBuildId() {
        val a =
            JSONArray(
                NativeImages.toJson(
                    "/data/app/base.apk!/lib/arm64-v8a/libapp.so 0x762b34f000 18698c4e5030f131 0x3000\n" +
                        "[vdso] 0x771c742000 - 0x2000\n",
                ),
            )
        assertEquals(2, a.length())
        val app = a.getJSONObject(0)
        assertEquals("0x762b34f000", app.getString("load_address"))
        assertEquals("18698c4e5030f131", app.getString("uuid"))
        assertEquals(0x3000L, app.getLong("image_size"))
        val vdso = a.getJSONObject(1)
        assertEquals("", vdso.getString("uuid"), "an image without a build id is still listed")
        assertEquals(0x2000L, vdso.getLong("image_size"))
    }

    @Test
    fun filesFromOlderSdksStillParse() {
        val a = JSONArray(NativeImages.toJson("libc.so 0x1000 abcd\napp_process 0x2000 \n"))
        assertEquals("abcd", a.getJSONObject(0).getString("uuid"))
        assertFalse(a.getJSONObject(0).has("image_size"))
        assertEquals("", a.getJSONObject(1).getString("uuid"))
    }

    @Test
    fun aPathWithSpacesKeepsItsFields() {
        val a =
            JSONArray(
                NativeImages.toJson(
                    "/data/app/My App/lib/arm64/lib a b.so 0x762b34f000 18698c4e5030f131 0x3000\n" +
                        "/data/app/My App/libnoid.so 0x771c742000 - 0x2000\n",
                ),
            )
        assertEquals(2, a.length())
        val app = a.getJSONObject(0)
        assertEquals("/data/app/My App/lib/arm64/lib a b.so", app.getString("name"))
        assertEquals("0x762b34f000", app.getString("load_address"))
        assertEquals("18698c4e5030f131", app.getString("uuid"))
        assertEquals(0x3000L, app.getLong("image_size"))
        val noId = a.getJSONObject(1)
        assertEquals("/data/app/My App/libnoid.so", noId.getString("name"))
        assertEquals("0x771c742000", noId.getString("load_address"))
        assertEquals("", noId.getString("uuid"))
        assertEquals(0x2000L, noId.getLong("image_size"))
    }
}
