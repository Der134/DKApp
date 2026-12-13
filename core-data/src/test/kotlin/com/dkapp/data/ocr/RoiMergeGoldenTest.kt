package com.dkapp.data.ocr

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test

class RoiMergeGoldenTest {

    @Test
    fun `mergeFullAndRoiTexts and shouldRunRoiPass match shared golden fixture`() {
        val stream = javaClass.classLoader!!.getResourceAsStream("p17_roi_merge_golden.json")
        assertNotNull("Missing p17_roi_merge_golden.json test resource", stream)
        val root = JSONObject(stream!!.bufferedReader(Charsets.UTF_8).use { it.readText() })

        val mergeCases = root.getJSONArray("merge_cases")
        for (i in 0 until mergeCases.length()) {
            val obj = mergeCases.getJSONObject(i)
            val name = obj.getString("name")
            val full = obj.getString("full")
            val roisJson = obj.getJSONArray("rois")
            val rois = ArrayList<Pair<RoiZone, String>>(roisJson.length())
            for (j in 0 until roisJson.length()) {
                val pair = roisJson.getJSONArray(j)
                rois += RoiZone.valueOf(pair.getString(0)) to pair.getString(1)
            }
            val expected = obj.getString("expected")
            val actual = EdgeMicroTextRoiDetector.mergeFullAndRoiTexts(full, rois)
            assertEquals("Golden merge mismatch for $name", expected, actual)
        }

        val gateCases = root.getJSONArray("gate_cases")
        for (i in 0 until gateCases.length()) {
            val obj = gateCases.getJSONObject(i)
            val name = obj.getString("name")
            val full = obj.getString("full")
            val expected = obj.getBoolean("expected")
            assertEquals("Golden gate mismatch for $name", expected, EdgeMicroTextRoiDetector.shouldRunRoiPass(full))
        }
    }

    @Test
    fun `shouldRunRoiPass returns false for null`() {
        assertFalse(EdgeMicroTextRoiDetector.shouldRunRoiPass(null))
    }
}
