/*
 * Copyright 2026 Samuele Cornia
 *
 * This program is free software: you can redistribute it and/or modify it under the
 * terms of the GNU Lesser General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 * PARTICULAR PURPOSE. See the GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License along with
 * this program. If not, see <http://www.gnu.org/licenses/>.
 */
package org.oscim.layers.tile;

import org.oscim.layers.Layer;
import org.oscim.map.Map;
import org.oscim.renderer.GLViewport;
import org.oscim.renderer.LayerRenderer;
import org.oscim.renderer.bucket.RenderBucket;
import org.oscim.renderer.bucket.RenderBuckets;

/**
 * Draws the tiles in two passes, split at the hillshading element of the theme, so that
 * a hillshading layer can go in between: this renderer draws what is below the element,
 * the layer of {@link #createUpperLayer} the rest.
 * The position of the hillshading in the theme works as in Mapsforge.
 */
public class TwoPassTileRenderer extends VectorTileRenderer {

    private boolean mUpperPass;

    private final LayerRenderer mUpperRenderer = new LayerRenderer() {
        @Override
        public void update(GLViewport v) {
            setReady(TwoPassTileRenderer.this.isReady());
        }

        @Override
        public void render(GLViewport v) {
            renderUpper(v);
        }
    };

    /**
     * @return a new layer that draws the upper pass, to add above the hillshading layer.
     */
    public Layer createUpperLayer(Map map) {
        return new UpperLayer(map, mUpperRenderer);
    }

    private synchronized void renderUpper(GLViewport v) {
        /* the fade-in of new tiles would cover the hillshading */
        int overdrawColor = mOverdrawColor;
        mOverdrawColor = 0;
        mUpperPass = true;
        render(v);
        mUpperPass = false;
        mOverdrawColor = overdrawColor;
    }

    @Override
    protected void drawBuckets(RenderBucket b, RenderBuckets buckets, GLViewport v, float scale, float zoomDiv) {
        while (b != null) {
            if (b.aboveHillshading != mUpperPass) {
                b = b.next;
                continue;
            }

            /* cut the list where the pass changes, the bucket renderers draw
             * all consecutive buckets of the same type */
            RenderBucket last = b;
            while (last.next != null && last.next.aboveHillshading == mUpperPass)
                last = last.next;

            RenderBucket next = last.next;
            last.next = null;
            super.drawBuckets(b, buckets, v, scale, zoomDiv);
            last.next = next;
            b = next;
        }
    }

    private static class UpperLayer extends Layer {
        UpperLayer(Map map, LayerRenderer renderer) {
            super(map);
            mRenderer = renderer;
        }
    }
}
