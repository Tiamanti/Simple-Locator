package com.example.simplelocator.map

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

object WorldMapParser {
    @Volatile private var cached: List<FloatArray>? = null

    fun parse(context: Context): List<FloatArray> {
        cached?.let { return it }
        val text = context.assets.open("ne_110m_countries.geojson").bufferedReader().readText()
        val features = JSONObject(text).getJSONArray("features")
        val result = mutableListOf<FloatArray>()
        for (fi in 0 until features.length()) {
            val geometry = features.getJSONObject(fi).getJSONObject("geometry")
            val coords = geometry.getJSONArray("coordinates")
            when (geometry.getString("type")) {
                "Polygon"      -> addPolygon(coords, result)
                "MultiPolygon" -> {
                    for (pi in 0 until coords.length()) addPolygon(coords.getJSONArray(pi), result)
                }
            }
        }
        return result.also { cached = it }
    }

    private fun addPolygon(polygon: JSONArray, out: MutableList<FloatArray>) {
        val ring = polygon.getJSONArray(0)   // exterior ring only
        val arr = FloatArray(ring.length() * 2)
        for (i in 0 until ring.length()) {
            val coord = ring.getJSONArray(i)
            val (nx, ny) = MapProjection.lonLatToNormalized(coord.getDouble(0), coord.getDouble(1))
            arr[i * 2]     = nx
            arr[i * 2 + 1] = ny
        }
        out.add(arr)
    }
}
