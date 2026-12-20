/*
 * Copyright 2014 Hannes Janetzek
 * Copyright 2016 devemux86
 * Copyright 2026 Samuele Cornia
 *
 * This file is part of the OpenScienceMap project (http://www.opensciencemap.org).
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

import org.oscim.backend.GL;
import org.oscim.core.Tile;
import org.oscim.renderer.GLMatrix;
import org.oscim.renderer.GLViewport;
import org.oscim.renderer.LayerRenderer;
import org.oscim.renderer.MapRenderer;
import org.oscim.renderer.bucket.*;
import org.oscim.theme.styles.AreaStyle;
import org.oscim.utils.FastMath;

import static org.oscim.backend.GLAdapter.gl;
import static org.oscim.layers.tile.MapTile.PROXY_GRAMPA;
import static org.oscim.layers.tile.MapTile.PROXY_PARENT;
import static org.oscim.layers.tile.MapTile.State.READY;
import static org.oscim.renderer.MapRenderer.COORD_SCALE;
import static org.oscim.renderer.bucket.RenderBucket.*;

/**
 * The vector map drawn in two passes over the same tiles, so that layers can go in between
 * (e.g. hillshading above land cover but below roads): this renderer, at the vector layer's place, draws only the terrain areas
 * (area styles whose id starts with {@link #TERRAIN_PREFIX}: land cover and water); {@link #upper}
 * is the renderer of a second layer, put above hillshade and slope, that draws everything else
 * (roads, paths, buildings, contour lines...). Each pass keeps the theme's order among its own
 * elements. The tiles are read and prepared once; the upper pass reuses this one's tile set.
 *
 * Everything but the bucket filter is the same as {@link VectorTileRenderer}.
 */
public class SplitVectorTileRenderer extends VectorTileRenderer {

    /** Area styles with an id starting with this are drawn in the lower pass. */
    public static final String TERRAIN_PREFIX = "terrain";

    /** One draw serial for both passes: a tile's lastDraw must not match the other pass's. */
    private static int sSerial;

    public final LayerRenderer upper = new Upper();

    /** false: everything in this pass (as VTM's own renderer), for a theme without terrain ids. */
    private volatile boolean split = true;

    public void setSplit(boolean on) {
        split = on;
    }

    private final Pass lower = new Pass(true);
    private final Pass top = new Pass(false);

    @Override
    public synchronized void render(GLViewport v) {
        lower.render(v);
    }

    private class Upper extends LayerRenderer {
        @Override
        public void update(GLViewport v) {
            setReady(split && SplitVectorTileRenderer.this.isReady());
        }

        @Override
        public void render(GLViewport v) {
            synchronized (SplitVectorTileRenderer.this) {
                top.render(v);
            }
        }
    }

    static boolean isTerrain(RenderBucket b) {
        AreaStyle a = null;
        if (b.type == POLYGON) a = ((PolygonBucket) b).area;
        else if (b.type == MESH) a = ((MeshBucket) b).area;
        return a != null && a.style != null && a.style.startsWith(TERRAIN_PREFIX);
    }

    private final class Pass {
        private final boolean terrain;
        private final GLMatrix clipProj = new GLMatrix();
        private final GLMatrix clipMVP = new GLMatrix();
        private int clipMode;
        private int serial;

        Pass(boolean terrain) {
            this.terrain = terrain;
        }

        boolean wanted(RenderBucket b) {
            return !split || isTerrain(b) == terrain;
        }

        void render(GLViewport v) {
            clipProj.copy(v.proj);
            clipProj.setValue(10, 0);
            clipProj.setValue(14, 0);
            clipProj.multiplyRhs(v.view);

            clipMode = PolygonBucket.CLIP_STENCIL;

            int tileCnt = mDrawTiles.cnt + mProxyTileCnt;
            MapTile[] tiles = mDrawTiles.tiles;
            boolean drawProxies = false;

            serial = ++sSerial;

            for (int i = 0; i < tileCnt; i++) {
                MapTile t = tiles[i];
                if (t.isVisible && !t.state(READY)) {
                    gl.depthMask(true);
                    gl.clear(GL.DEPTH_BUFFER_BIT);
                    gl.depthFunc(GL.ALWAYS);
                    clipMode = PolygonBucket.CLIP_DEPTH;
                    drawProxies = true;
                    break;
                }
            }

            for (int i = 0; i < tileCnt; i++) {
                MapTile t = tiles[i];
                if (t.isVisible && t.state(READY))
                    drawTile(t, v, 0);
            }

            if (!drawProxies)
                return;

            gl.depthFunc(GL.LESS);

            boolean preferParent = (v.pos.getZoomScale() < 1.5)
                    || (v.pos.zoomLevel < tiles[0].zoomLevel);

            if (preferParent) {
                for (int i = 0; i < tileCnt; i++) {
                    MapTile t = tiles[i];
                    if ((!t.isVisible) || (t.lastDraw == serial))
                        continue;
                    if (!drawParent(t, v))
                        drawChildren(t, v);
                }
            } else {
                for (int i = 0; i < tileCnt; i++) {
                    MapTile t = tiles[i];
                    if ((!t.isVisible) || (t.lastDraw == serial))
                        continue;
                    drawChildren(t, v);
                }
                for (int i = 0; i < tileCnt; i++) {
                    MapTile t = tiles[i];
                    if ((!t.isVisible) || (t.lastDraw == serial))
                        continue;
                    drawParent(t, v);
                }
            }

            for (int i = 0; i < tileCnt; i++) {
                MapTile t = tiles[i];
                if ((!t.isVisible) || (t.lastDraw == serial))
                    continue;
                drawGrandParent(t, v);
            }

            gl.depthMask(false);
        }

        private void drawTile(MapTile tile, GLViewport v, int proxyLevel) {
            if (tile.lastDraw == serial)
                return;
            tile.lastDraw = serial;

            RenderBuckets buckets = (tile.holder == null)
                    ? tile.getBuckets()
                    : tile.holder.getBuckets();

            if (buckets == null || buckets.vbo == null)
                return;

            double tileScale = Tile.SIZE * v.pos.scale;
            float x = (float) ((tile.x - v.pos.x) * tileScale);
            float y = (float) ((tile.y - v.pos.y) * tileScale);
            float scale = (float) (v.pos.scale / (1 << tile.zoomLevel));

            v.mvp.setTransScale(x, y, scale / COORD_SCALE);
            v.mvp.multiplyLhs(v.viewproj);

            clipMVP.setTransScale(x, y, scale / COORD_SCALE);
            clipMVP.multiplyLhs(clipProj);

            float zoomDiv = FastMath.pow(tile.zoomLevel - v.pos.zoomLevel);

            buckets.bind();

            PolygonBucket.Renderer.clip(clipMVP, clipMode);
            boolean first = true;

            // runs of consecutive wanted buckets, each cut off from the rest while it is drawn,
            // so that VTM's batching (consecutive polygons, meshes) never crosses into the other pass
            RenderBucket b = buckets.get();
            while (b != null) {
                if (!wanted(b)) {
                    b = b.next;
                    continue;
                }
                RenderBucket last = b;
                while (last.next != null && wanted(last.next))
                    last = last.next;
                RenderBucket after = last.next;
                last.next = null;
                try {
                    RenderBucket r = b;
                    while (r != null) {
                        switch (r.type) {
                            case POLYGON:
                                r = PolygonBucket.Renderer.draw(r, v, zoomDiv, first);
                                first = false;
                                gl.stencilFunc(GL.EQUAL, 0x80, 0x80);
                                break;
                            case LINE:
                                r = LineBucket.Renderer.draw(r, v, scale, buckets);
                                break;
                            case TEXLINE:
                                r = LineTexBucket.Renderer.draw(r, v, zoomDiv, buckets);
                                break;
                            case MESH:
                                r = MeshBucket.Renderer.draw(r, v);
                                break;
                            case HAIRLINE:
                                r = HairLineBucket.Renderer.draw(r, v);
                                break;
                            case BITMAP:
                                r = BitmapBucket.Renderer.draw(r, v, 1, mLayerAlpha);
                                break;
                            case CIRCLE:
                                r = CircleBucket.Renderer.draw(r, v);
                                break;
                            default:
                                r = r.next;
                                break;
                        }
                        buckets.bind();
                    }
                } finally {
                    last.next = after;
                }
                b = after;
            }

            // the fade-in of new tiles (background color over them) only in the lower pass:
            // in the upper one it would cover the hillshade below
            long fadeTime = tile.fadeTime;
            if (fadeTime == 0) {
                if (tile.holder == null) {
                    fadeTime = getMinFade(tile, proxyLevel);
                } else {
                    fadeTime = tile.holder.fadeTime;
                    if (fadeTime == 0)
                        fadeTime = getMinFade(tile.holder, proxyLevel);
                }
                tile.fadeTime = fadeTime;
            }

            long dTime = MapRenderer.frametime - fadeTime;

            if (!terrain || mOverdrawColor == 0 || dTime > FADE_TIME) {
                PolygonBucket.Renderer.drawOver(clipMVP, 0, 1);
                return;
            }

            float fade = 1 - dTime / FADE_TIME;
            PolygonBucket.Renderer.drawOver(clipMVP, mOverdrawColor, fade * fade);
            MapRenderer.animate();
        }

        private boolean drawChildren(MapTile t, GLViewport v) {
            int drawn = 0;
            for (int i = 0; i < 4; i++) {
                MapTile c = t.getProxyChild(i, READY);
                if (c == null)
                    continue;
                drawTile(c, v, 1);
                drawn++;
            }
            if (drawn == 4) {
                t.lastDraw = serial;
                return true;
            }
            return false;
        }

        private boolean drawParent(MapTile t, GLViewport v) {
            MapTile proxy = t.getProxy(PROXY_PARENT, READY);
            if (proxy != null) {
                drawTile(proxy, v, -1);
                t.lastDraw = serial;
                return true;
            }
            return false;
        }

        private void drawGrandParent(MapTile t, GLViewport v) {
            MapTile proxy = t.getProxy(PROXY_GRAMPA, READY);
            if (proxy != null) {
                drawTile(proxy, v, -2);
                t.lastDraw = serial;
            }
        }
    }
}
