package dev.datapagan.heatmap

object DepthWalls {
    init {
        System.loadLibrary("walls")
    }

    private external fun fitEvidence(cells: FloatArray, path: FloatArray): FloatArray

    /**
     * Fits estimated walls to depth evidence seen from above, in metres in the AR world's x and z.
     *
     * [cells] has 11 numbers for each 5 cm cell: its x and z index, the hit weight in each 25 cm
     * band from 0 to 2 m above the floor, and the weight of the rays that passed through it. A cell
     * may come more than once; its weights add up. [path] has 3 for each walked position: a number
     * that changes after a tracking gap, x and z.
     */
    fun extract(cells: FloatArray, path: FloatArray): List<Wall> =
        fitEvidence(cells, path).asList().chunked(4).map { (x, y, u, v) ->
            Wall(Pt(x, y), Pt(u, v), estimated = true)
        }
}
