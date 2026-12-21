package meblox;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Hashtable;
import java.util.Vector;

/**
 * Imports Part geometry, Terrain data, and basic behaviors from Roblox
 * binary (.rbxl) or XML (.rbxlx) place files for J2ME (CLDC 1.1 / MIDP + M3G).
 */
public final class RobloxMapImporter {
    private static final int MAX_FILE = 20 * 1024 * 1024;
    private static final int MAX_PARTS = 10000;
    private static final int MAX_TERRAIN_VOXELS = 4000;
    private static final float TERRAIN_VOXEL_STUDS = 4.0f;
    private static final float STUD_TO_GAME_UNIT = 0.4f;
    private static final float MIN_BLOCK_THICKNESS = 0.08f;

    public static final int EFFECT_KILL = 1, EFFECT_SIT = 2, EFFECT_BOUNCE = 4;

    // Roblox Terrain material IDs (subset / common enums)
    private static final int MAT_WATER = 17;
    private static final int MAT_GLACIER = 18;
    private static final int MAT_ICE = 19;
    private static final int MAT_SAND = 12;
    private static final int MAT_SANDSTONE = 13;
    private static final int MAT_MUD = 14;
    private static final int MAT_GROUND = 15;
    private static final int MAT_ROCK = 16;
    private static final int MAT_SLATE = 20;
    private static final int MAT_CONCRETE = 21;
    private static final int MAT_ASPHALT = 22;
    private static final int MAT_BRICK = 23;
    private static final int MAT_COBBLESTONE = 24;
    private static final int MAT_GRASS = 1;
    private static final int MAT_LEAFY_GRASS = 2;
    private static final int MAT_SNOW = 11;

    private static float[] spawnPoint;
    private static float[][] visualBlocks;
    private static float[][] terrainBlocks;
    private static float[] terrainOccupancies;
    private static int terrainWaterColor = 0x0C545C;

    private RobloxMapImporter() {}

    private static final class Reader {
        byte[] b;
        int length, p;

        Reader(byte[] data, int size) {
            b = data;
            length = size;
        }

        int u8() throws Exception {
            need(1);
            return b[p++] & 255;
        }

        int i32() throws Exception {
            need(4);
            int v = (b[p] & 255)
                    | ((b[p + 1] & 255) << 8)
                    | ((b[p + 2] & 255) << 16)
                    | (b[p + 3] << 24);
            p += 4;
            return v;
        }

        float f32le() throws Exception {
            return Float.intBitsToFloat(i32());
        }

        String str() throws Exception {
            int n = i32();
            if (n < 0 || n > length - p) throw new Exception("RBXL: string size is invalid");
            String s = new String(b, p, n, "UTF-8");
            p += n;
            return s;
        }

        byte[] rawBlob() throws Exception {
            int n = i32();
            if (n < 0 || n > length - p) throw new Exception("RBXL: blob size is invalid");
            byte[] r = new byte[n];
            System.arraycopy(b, p, r, 0, n);
            p += n;
            return r;
        }

        void skipStr() throws Exception {
            int n = i32();
            if (n < 0 || n > length - p) throw new Exception("RBXL: string size is invalid");
            p += n;
        }

        void need(int n) throws Exception {
            if (n < 0 || n > length - p) throw new Exception("RBXL: unexpected end of file");
        }

        void advance(int n) throws Exception {
            need(n);
            p += n;
        }

        byte[] bytes(int n) throws Exception {
            need(n);
            byte[] r = new byte[n];
            System.arraycopy(b, p, r, 0, n);
            p += n;
            return r;
        }
    }

    private static final class MapBuffer extends ByteArrayOutputStream {
        MapBuffer(int initialSize) {
            super(initialSize);
        }

        byte[] data() {
            return buf;
        }

        int length() {
            return count;
        }
    }

    private static final class Part {
        int ref, color = 0xA3A2A5, behavior, shape = 1;
        float occupancy = 1.0f;
        String name = "";
        float x, y, z, sx = 4, sy = 1, sz = 4;
        boolean hasFrame, hasSize, spawn, canCollide = true, visible = true, isTerrain;

        Part(int r) {
            ref = r;
        }
    }

    private static final class TerrainData {
        float x, y, z;
        float sx = 2044f, sy = 252f, sz = 2044f;
        boolean hasFrame, hasSize;
        byte[] physicsGrid;
        byte[] smoothGrid;
        byte[] materials;
        byte[] materialColors;
        int waterColor = 0x0C545C;
    }

    private static final class ClassInfo {
        int id;
        String name;
        int[] refs, parentRefs;
        String[] sources;
        Part[] parts;
        TerrainData[] terrains;

        ClassInfo(int i, String n, int[] r) {
            id = i;
            name = n;
            refs = r;
            parentRefs = new int[r.length];
            if (isScript(n)) sources = new String[r.length];
            if ("Terrain".equals(n)) {
                terrains = new TerrainData[r.length];
                for (int k = 0; k < r.length; k++) {
                    terrains[k] = new TerrainData();
                }
            } else if (isPart(n)) {
                parts = new Part[r.length];
                boolean isSpawn = "SpawnLocation".equals(n);
                boolean isSeat = "Seat".equals(n) || "VehicleSeat".equals(n);
                int defaultShape = "Ball".equals(n) ? 0 : ("Cylinder".equals(n) ? 2 : 1);
                for (int k = 0; k < r.length; k++) {
                    Part pt = new Part(r[k]);
                    pt.spawn = isSpawn;
                    pt.shape = defaultShape;
                    if (isSeat) pt.behavior |= EFFECT_SIT;
                    parts[k] = pt;
                }
            }
        }
    }

    private static final class XmlFrame {
        String className, name;
        int start;
        Part parentPart;
        TerrainData parentTerrain;

        XmlFrame(String c, int s, String n, Part p, TerrainData t) {
            className = c;
            start = s;
            name = n;
            parentPart = p;
            parentTerrain = t;
        }
    }

    public static float[][] load(InputStream input) throws Exception {
        spawnPoint = null;
        visualBlocks = null;
        terrainBlocks = null;
        terrainOccupancies = null;
        terrainWaterColor = 0x0C545C;

        int hint = 32768;
        try {
            int avail = input.available();
            if (avail > hint && avail <= MAX_FILE) hint = avail;
        } catch (Throwable ignored) {}

        MapBuffer out = new MapBuffer(hint);
        byte[] buf = new byte[8192];
        int n;
        while ((n = input.read(buf)) != -1) {
            if (n > MAX_FILE - out.length()) throw new Exception("Map file is larger than 20 MB");
            out.write(buf, 0, n);
        }
        byte[] file = out.data();
        int fileLength = out.length();
        out = null;
        if (fileLength == 0) throw new Exception("Empty map file");

        int head = 0;
        while (head < fileLength && (file[head] == ' ' || file[head] == '\t' || file[head] == '\r' || file[head] == '\n')) {
            head++;
        }
        if (head + 3 <= fileLength && (file[head] & 255) == 0xEF && (file[head + 1] & 255) == 0xBB && (file[head + 2] & 255) == 0xBF) {
            head += 3;
        }
        if (head < fileLength && file[head] == '<' && !(fileLength - head > 7 && file[head + 7] == '!')) {
            String xml = new String(file, head, fileLength - head, "UTF-8");
            file = null;
            return loadXml(xml);
        }
        return loadModernBinary(file, fileLength);
    }

    /** Version-0 binary RBXL reader with zero-copy chunk views, LZ4 decompression, and Terrain support. */
    private static float[][] loadModernBinary(byte[] file, int fileLength) throws Exception {
        if (fileLength < 32) throw new Exception("Not a Roblox .rbxl file");
        Reader r = new Reader(file, fileLength);
        byte[] magic = r.bytes(14);
        String signature = new String(magic, 0, 8, "UTF-8");
        if (!"<roblox!".equals(signature)) throw new Exception("Choose a binary .rbxl place file");
        if (r.u8() != 0 || r.u8() != 0) throw new Exception("Unsupported RBXL version");
        int classCount = r.i32(), instanceCount = r.i32();
        r.advance(8);
        if (classCount < 0 || classCount > 4000 || instanceCount < 0 || instanceCount > 40000) {
            throw new Exception("Map has too many Roblox objects");
        }

        Vector classes = new Vector(Math.min(classCount, 256));
        long decodedBytes = 0;
        while (r.p + 16 <= r.length) {
            String chunk = new String(r.bytes(4), "UTF-8");
            int compressed = r.i32(), size = r.i32();
            r.advance(4);
            if (size < 0 || size > MAX_FILE || compressed < 0 || compressed > r.length - r.p || (compressed == 0 && size > r.length - r.p)) {
                throw new Exception("RBXL: invalid chunk size");
            }
            decodedBytes += (long) size;
            if (decodedBytes > MAX_FILE) throw new Exception("RBXL: decompressed data exceeds 20 MB");
            if ("END".equals(chunk.substring(0, 3))) break;

            Reader chunkReader;
            if (compressed > 0) {
                int start = r.p;
                r.advance(compressed);
                if (compressed >= 4 && (file[start] & 255) == 0x28 && (file[start + 1] & 255) == 0xb5 && (file[start + 2] & 255) == 0x2f && (file[start + 3] & 255) == 0xfd) {
                    throw new Exception("This RBXL uses Zstandard compression; export an uncompressed/LZ4 copy from Studio");
                }
                byte[] body = inflateLz4(file, start, compressed, size);
                chunkReader = new Reader(body, size);
            } else {
                chunkReader = new Reader(file, r.p + size);
                chunkReader.p = r.p;
                r.advance(size);
            }

            if ("INST".equals(chunk)) readInstances(chunkReader, classes);
            else if ("PROP".equals(chunk)) readProperty(chunkReader, classes);
            else if ("PRNT".equals(chunk)) readParents(chunkReader, classes);
        }
        file = null;

        Vector parts = new Vector();
        Vector generatedTerrainParts = new Vector();

        for (int c = 0; c < classes.size(); c++) {
            ClassInfo ci = (ClassInfo) classes.elementAt(c);
            if ("Terrain".equals(ci.name) && ci.terrains != null) {
                for (int t = 0; t < ci.terrains.length; t++) {
                    buildTerrainParts(ci.terrains[t], generatedTerrainParts);
                }
            } else if (isPart(ci.name) && ci.parts != null) {
                for (int j = 0; j < ci.parts.length; j++) {
                    Part p = ci.parts[j];
                    if (p.hasFrame && p.hasSize && p.sx > 0 && p.sy > 0 && p.sz > 0) {
                        parts.addElement(p);
                    }
                }
            }
        }

        applyBinaryScriptBehaviors(classes);
        classes.removeAllElements();
        return finishParts(parts, generatedTerrainParts);
    }

    private static float[][] loadXml(String xml) throws Exception {
        if (xml.indexOf("<roblox") < 0) throw new Exception("Choose a Roblox .rbxl map");
        Vector parts = new Vector();
        Vector generatedTerrainParts = new Vector();
        Vector stack = new Vector();
        int cursor = 0;
        int len = xml.length();

        while (cursor < len) {
            int open = xml.indexOf("<Item", cursor);
            int close = xml.indexOf("</Item>", cursor);
            if (open < 0 && close < 0) break;

            if (open >= 0 && (close < 0 || open < close)) {
                int itemEnd = xml.indexOf('>', open);
                if (itemEnd < 0) break;
                String itemTag = xml.substring(open, itemEnd + 1);
                String className = xmlAttribute(itemTag, "class");
                boolean selfClosing = itemTag.endsWith("/>");
                cursor = itemEnd + 1;

                Part parentPart = null;
                TerrainData parentTerrain = null;
                for (int i = stack.size() - 1; i >= 0; i--) {
                    XmlFrame f = (XmlFrame) stack.elementAt(i);
                    if (parentPart == null && f.parentPart != null) parentPart = f.parentPart;
                    if (parentTerrain == null && f.parentTerrain != null) parentTerrain = f.parentTerrain;
                    if (parentPart != null && parentTerrain != null) break;
                }

                Part createdPart = null;
                TerrainData createdTerrain = null;
                String itemName = "";

                int propsAt = xml.indexOf("<Properties", cursor);
                int nextOpen = xml.indexOf("<Item", cursor);
                int nextClose = xml.indexOf("</Item>", cursor);
                int boundary = nextOpen;
                if (nextClose >= 0 && (boundary < 0 || nextClose < boundary)) boundary = nextClose;

                if (propsAt >= 0 && (boundary < 0 || propsAt < boundary)) {
                    int propsStart = xml.indexOf('>', propsAt);
                    int propsEnd = propsStart >= 0 ? xml.indexOf("</Properties>", propsStart) : -1;
                    if (propsStart >= 0 && propsEnd >= 0) {
                        String props = xml.substring(propsStart + 1, propsEnd);
                        String nameProp = xmlProperty(props, "Name");
                        if (nameProp != null) itemName = xmlText(nameProp).trim();

                        if ("Terrain".equals(className)) {
                            TerrainData td = new TerrainData();
                            parseTerrainProperties(props, td);
                            buildTerrainParts(td, generatedTerrainParts);
                            createdTerrain = td;
                        } else if (isPart(className)) {
                            String frame = xmlProperty(props, "CFrame");
                            String size = xmlProperty(props, "size");
                            if (size == null) size = xmlProperty(props, "Size");
                            if (frame != null && size != null) {
                                Part p = new Part(0);
                                p.name = itemName;
                                p.spawn = "SpawnLocation".equals(className);
                                if ("Seat".equals(className) || "VehicleSeat".equals(className)) {
                                    p.behavior |= EFFECT_SIT;
                                }
                                p.x = xmlChildFloatSafe(frame, "X", 0f);
                                p.y = xmlChildFloatSafe(frame, "Y", 0f);
                                p.z = xmlChildFloatSafe(frame, "Z", 0f);
                                p.sx = Math.abs(xmlChildFloatSafe(size, "X", 4f));
                                p.sy = Math.abs(xmlChildFloatSafe(size, "Y", 1f));
                                p.sz = Math.abs(xmlChildFloatSafe(size, "Z", 4f));
                                p.hasFrame = p.hasSize = true;

                                String brick = xmlProperty(props, "BrickColor");
                                if (brick != null) {
                                    try {
                                        p.color = brickColor(Integer.parseInt(xmlText(brick).trim()));
                                    } catch (Exception ignored) {}
                                }
                                String color = xmlProperty(props, "Color");
                                if (color == null) color = xmlProperty(props, "Color3uint8");
                                if (color != null) {
                                    try {
                                        if (color.indexOf("Color3uint8") >= 0) {
                                            String raw = xmlText(color).trim();
                                            if (raw.indexOf('<') < 0 && raw.length() > 0) {
                                                long packed = Long.parseLong(raw);
                                                p.color = (int) (packed & 0xFFFFFFL);
                                            } else {
                                                p.color = rgb(
                                                        xmlChildFloatSafe(color, "R", 0f) / 255f,
                                                        xmlChildFloatSafe(color, "G", 0f) / 255f,
                                                        xmlChildFloatSafe(color, "B", 0f) / 255f);
                                            }
                                        } else {
                                            p.color = rgb(
                                                    xmlChildFloatSafe(color, "R", 0.64f),
                                                    xmlChildFloatSafe(color, "G", 0.64f),
                                                    xmlChildFloatSafe(color, "B", 0.65f));
                                        }
                                    } catch (Exception ignored) {}
                                }
                                String transparency = xmlProperty(props, "Transparency");
                                if (transparency != null) {
                                    try {
                                        p.visible = Float.parseFloat(xmlText(transparency).trim()) < 1.0f;
                                    } catch (Exception ignored) {}
                                }
                                String canCollide = xmlProperty(props, "CanCollide");
                                if (canCollide != null) {
                                    p.canCollide = "true".equalsIgnoreCase(xmlText(canCollide).trim());
                                }
                                String shape = xmlProperty(props, "shape");
                                if (shape == null) shape = xmlProperty(props, "Shape");
                                if (shape != null) {
                                    try {
                                        p.shape = Integer.parseInt(xmlText(shape).trim());
                                    } catch (Exception ignored) {}
                                }
                                if (p.sx > 0 && p.sy > 0 && p.sz > 0) {
                                    parts.addElement(p);
                                    createdPart = p;
                                }
                            }
                        } else if (isScript(className) && parentPart != null) {
                            String src = xmlProperty(props, "Source");
                            if (src != null) parentPart.behavior |= scriptBehavior(xmlText(src));
                        }
                        cursor = propsEnd + 13;
                    }
                }

                if (selfClosing) continue;
                stack.addElement(new XmlFrame(
                        className,
                        cursor,
                        itemName,
                        createdPart != null ? createdPart : parentPart,
                        createdTerrain != null ? createdTerrain : parentTerrain));
            } else {
                if (stack.size() > 0) stack.removeElementAt(stack.size() - 1);
                cursor = close + 7;
            }
        }
        return finishParts(parts, generatedTerrainParts);
    }

    private static void parseTerrainProperties(String props, TerrainData td) {
        String frame = xmlProperty(props, "CFrame");
        if (frame != null) {
            td.x = xmlChildFloatSafe(frame, "X", 0f);
            td.y = xmlChildFloatSafe(frame, "Y", 0f);
            td.z = xmlChildFloatSafe(frame, "Z", 0f);
            td.hasFrame = true;
        }
        String size = xmlProperty(props, "size");
        if (size == null) size = xmlProperty(props, "Size");
        if (size != null) {
            td.sx = Math.abs(xmlChildFloatSafe(size, "X", 2044f));
            td.sy = Math.abs(xmlChildFloatSafe(size, "Y", 252f));
            td.sz = Math.abs(xmlChildFloatSafe(size, "Z", 2044f));
            td.hasSize = true;
        }
        String water = xmlProperty(props, "WaterColor");
        if (water != null) {
            td.waterColor = rgb(
                    xmlChildFloatSafe(water, "R", 0.047f),
                    xmlChildFloatSafe(water, "G", 0.329f),
                    xmlChildFloatSafe(water, "B", 0.361f));
        }
        String phys = xmlProperty(props, "PhysicsGrid");
        if (phys != null) {
            try {
                td.physicsGrid = decodeBase64(xmlText(phys));
            } catch (Exception ignored) {}
        }
        String smooth = xmlProperty(props, "SmoothGrid");
        if (smooth != null) {
            try {
                td.smoothGrid = decodeBase64(xmlText(smooth));
            } catch (Exception ignored) {}
        }
        String mats = xmlProperty(props, "Materials");
        if (mats != null) {
            try {
                td.materials = decodeBase64(xmlText(mats));
            } catch (Exception ignored) {}
        }
        String matCols = xmlProperty(props, "MaterialColors");
        if (matCols != null) {
            try {
                td.materialColors = decodeBase64(xmlText(matCols));
            } catch (Exception ignored) {}
        }
    }

    /**
     * Computes continuous column elevation & drop from SmoothGrid occupancy so hills
     * and valleys are preserved without snapping to coarse whole-voxel steps.
     */
    private static void buildTerrainParts(TerrainData td, Vector outParts) {
        if (td == null) return;
        terrainWaterColor = td.waterColor & 0xffffff;

        float centerX = td.hasFrame ? td.x : 0f;
        float centerY = td.hasFrame ? td.y : 0f;
        float centerZ = td.hasFrame ? td.z : 0f;
        float totalX = td.hasSize && td.sx > 0 ? td.sx : 2044f;
        float totalY = td.hasSize && td.sy > 0 ? td.sy : 252f;
        float totalZ = td.hasSize && td.sz > 0 ? td.sz : 2044f;

        if (td.smoothGrid != null && td.smoothGrid.length > 4) {
            int dataOffset = 1;
            int avail = td.smoothGrid.length - dataOffset;
            if (avail > 0) {
                int step = 1;
                while ((avail / step) > MAX_TERRAIN_VOXELS * 2) {
                    step++;
                }
                float cellStud = TERRAIN_VOXEL_STUDS * step;
                float minX = centerX - totalX * 0.5f;
                float minY = centerY - totalY * 0.5f;
                float minZ = centerZ - totalZ * 0.5f;

                int gridX = Math.max(1, (int) (totalX / cellStud));
                int gridZ = Math.max(1, (int) (totalZ / cellStud));
                int gridY = Math.max(1, (int) (totalY / cellStud));
                int sliceXZ = gridX * gridZ;

                if (avail >= gridX) {
                    int cols = Math.min(sliceXZ, MAX_TERRAIN_VOXELS);
                    int[] topGy = new int[cols];
                    int[] topOcc = new int[cols];
                    int[] topMat = new int[cols];
                    for (int c = 0; c < cols; c++) {
                        topGy[c] = -1;
                        topMat[c] = MAT_GRASS;
                    }

                    for (int i = 0; i < avail; i += step) {
                        int occ = td.smoothGrid[dataOffset + i] & 255;
                        if (occ < 32) continue;

                        int gx = i % gridX;
                        int gz = (i / gridX) % gridZ;
                        int gy = (i / sliceXZ) % gridY;
                        int colIdx = gx + gz * gridX;
                        if (colIdx < 0 || colIdx >= cols) continue;

                        if (gy > topGy[colIdx] || (gy == topGy[colIdx] && occ > topOcc[colIdx])) {
                            topGy[colIdx] = gy;
                            topOcc[colIdx] = occ;
                            topMat[colIdx] = (td.materials != null && i < td.materials.length)
                                    ? (td.materials[i] & 255)
                                    : MAT_GRASS;
                        }
                    }

                    int generated = 0;
                    for (int colIdx = 0; colIdx < cols && generated < MAX_TERRAIN_VOXELS; colIdx++) {
                        if (topGy[colIdx] < 0) continue;
                        int gx = colIdx % gridX;
                        int gz = colIdx / gridX;
                        float occNorm = clamp(topOcc[colIdx] / 255.0f);
                        // Elevation includes fractional voxel occupancy for hills and drops
                        float elevStuds = (topGy[colIdx] + occNorm) * cellStud;
                        float colHeight = Math.max(cellStud * 0.5f, elevStuds);

                        Part p = new Part(0);
                        p.name = "TerrainCell";
                        p.isTerrain = true;
                        p.occupancy = occNorm;
                        p.x = minX + (gx + 0.5f) * cellStud;
                        // Position column from bottom of terrain region up to elevStuds
                        p.y = minY + colHeight * 0.5f;
                        p.z = minZ + (gz + 0.5f) * cellStud;
                        p.sx = cellStud;
                        p.sy = colHeight;
                        p.sz = cellStud;
                        p.hasFrame = true;
                        p.hasSize = true;
                        p.color = terrainMaterialColor(topMat[colIdx], td.waterColor);
                        p.canCollide = (topMat[colIdx] != MAT_WATER);
                        p.visible = true;
                        outParts.addElement(p);
                        generated++;
                    }
                    if (generated > 0) return;
                }
            }
        }

        if (td.physicsGrid != null && td.physicsGrid.length > 0) {
            Part slab = new Part(0);
            slab.name = "TerrainBase";
            slab.isTerrain = true;
            slab.occupancy = 1.0f;
            slab.x = centerX;
            slab.y = centerY - 2.0f;
            slab.z = centerZ;
            slab.sx = Math.min(totalX, 128f);
            slab.sy = 4.0f;
            slab.sz = Math.min(totalZ, 128f);
            slab.hasFrame = true;
            slab.hasSize = true;
            slab.color = 0x4B974B;
            slab.canCollide = true;
            slab.visible = true;
            outParts.addElement(slab);
        }
    }

    private static int terrainMaterialColor(int matId, int waterCol) {
        switch (matId) {
            case MAT_WATER:
                return waterCol & 0xffffff;
            case MAT_SAND:
            case MAT_SANDSTONE:
                return 0xD7C59A;
            case MAT_ROCK:
            case MAT_SLATE:
            case MAT_COBBLESTONE:
                return 0x635F62;
            case MAT_MUD:
            case MAT_GROUND:
                return 0x694028;
            case MAT_SNOW:
            case MAT_GLACIER:
            case MAT_ICE:
                return 0xE5E4DF;
            case MAT_CONCRETE:
            case MAT_ASPHALT:
                return 0xA3A2A5;
            case MAT_BRICK:
                return 0xC4281C;
            case MAT_GRASS:
            case MAT_LEAFY_GRASS:
            default:
                return 0x4B974B;
        }
    }

    private static byte[] decodeBase64(String src) throws Exception {
        if (src == null) return new byte[0];
        int len = src.length();
        byte[] out = new byte[(len / 4) * 3 + 3];
        int outPos = 0;
        int acc = 0;
        int bits = 0;

        for (int i = 0; i < len; i++) {
            char c = src.charAt(i);
            if (c == ' ' || c == '\n' || c == '\r' || c == '\t') continue;
            if (c == '=') break;

            int val = -1;
            if (c >= 'A' && c <= 'Z') val = c - 'A';
            else if (c >= 'a' && c <= 'z') val = c - 'a' + 26;
            else if (c >= '0' && c <= '9') val = c - '0' + 52;
            else if (c == '+') val = 62;
            else if (c == '/') val = 63;
            else throw new Exception("Invalid Base64 character");

            acc = (acc << 6) | val;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out[outPos++] = (byte) ((acc >>> bits) & 0xFF);
            }
        }
        byte[] result = new byte[outPos];
        System.arraycopy(out, 0, result, 0, outPos);
        return result;
    }

    private static String xmlAttribute(String tag, String name) {
        int at = tag.indexOf(name + "=");
        if (at < 0) return "";
        int start = at + name.length() + 1;
        if (start >= tag.length()) return "";
        char quote = tag.charAt(start);
        if (quote != '\'' && quote != '\"') return "";
        int end = tag.indexOf(quote, start + 1);
        return end < 0 ? "" : tag.substring(start + 1, end);
    }

    private static String xmlProperty(String props, String name) {
        int at = props.indexOf("name=\"" + name + "\"");
        if (at < 0) at = props.indexOf("name='" + name + "'");
        if (at < 0) return null;
        int start = props.lastIndexOf('<', at);
        int end = props.indexOf('>', at);
        if (start < 0 || end < 0) return null;
        int nameEnd = start + 1;
        while (nameEnd < end && props.charAt(nameEnd) != ' ' && props.charAt(nameEnd) != '>') {
            nameEnd++;
        }
        String tag = props.substring(start + 1, nameEnd);
        int close = props.indexOf("</" + tag + ">", end);
        if (close < 0) return null;
        return props.substring(start, close + tag.length() + 3);
    }

    private static String xmlText(String prop) {
        int start = prop.indexOf('>') + 1;
        int end = prop.lastIndexOf('<');
        if (start <= 0 || end < start) return "";
        String raw = prop.substring(start, end);
        if (raw.startsWith("<![CDATA[") && raw.endsWith("]]>")) {
            return raw.substring(9, raw.length() - 3);
        }
        return raw;
    }

    private static float xmlChildFloatSafe(String prop, String child, float fallback) {
        try {
            return xmlChildFloat(prop, child);
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private static float xmlChildFloat(String prop, String child) throws Exception {
        String open = "<" + child + ">", close = "</" + child + ">";
        int start = prop.indexOf(open);
        if (start < 0) throw new Exception("Missing " + child + " in map part");
        start += open.length();
        int end = prop.indexOf(close, start);
        if (end < 0) throw new Exception("Invalid " + child + " in map part");
        return Float.parseFloat(prop.substring(start, end).trim());
    }

    private static float[][] finishParts(Vector parts, Vector terrainParts) throws Exception {
        Vector all = new Vector(parts.size() + terrainParts.size());
        for (int i = 0; i < parts.size(); i++) all.addElement(parts.elementAt(i));
        for (int i = 0; i < terrainParts.size(); i++) all.addElement(terrainParts.elementAt(i));

        if (all.size() == 0) throw new Exception("No importable Part or Terrain objects found in this map");
        if (all.size() > MAX_PARTS) {
            throw new Exception("Map has more than 10000 solid parts; simplify it in Roblox Studio first");
        }

        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
        float minZ = Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
        float minY = Float.MAX_VALUE;
        Part baseplate = null;

        Vector boundSource = parts.size() > 0 ? parts : all;
        for (int i = 0; i < boundSource.size(); i++) {
            Part p = (Part) boundSource.elementAt(i);
            minX = Math.min(minX, p.x - p.sx * 0.5f);
            maxX = Math.max(maxX, p.x + p.sx * 0.5f);
            minZ = Math.min(minZ, p.z - p.sz * 0.5f);
            maxZ = Math.max(maxZ, p.z + p.sz * 0.5f);
            minY = Math.min(minY, p.y - p.sy * 0.5f);
            if (!p.isTerrain && baseplate == null && "Baseplate".equalsIgnoreCase(p.name)) {
                baseplate = p;
            }
        }
        for (int i = 0; i < all.size(); i++) {
            Part p = (Part) all.elementAt(i);
            if (isTrampolineName(p.name)) p.behavior |= EFFECT_BOUNCE;
        }

        if (minX == Float.MAX_VALUE) minX = maxX = 0f;
        if (minZ == Float.MAX_VALUE) minZ = maxZ = 0f;
        if (minY == Float.MAX_VALUE) minY = 0f;

        float cx = baseplate == null ? (minX + maxX) * 0.5f : baseplate.x;
        float cz = baseplate == null ? (minZ + maxZ) * 0.5f : baseplate.z;
        float baseY = baseplate == null ? minY : baseplate.y - baseplate.sy * 0.5f;

        for (int i = 0; i < parts.size() && baseplate == null; i++) {
            Part p = (Part) parts.elementAt(i);
            if (p.spawn) {
                baseY = p.y - p.sy * 0.5f;
                break;
            }
        }

        // Align terrain bottom to parts minY so elevations and drops sit at map ground level
        float partMinY = Float.MAX_VALUE;
        for (int i = 0; i < parts.size(); i++) {
            Part p = (Part) parts.elementAt(i);
            partMinY = Math.min(partMinY, p.y - p.sy * 0.5f);
        }
        float terrainMinY = Float.MAX_VALUE;
        for (int i = 0; i < terrainParts.size(); i++) {
            Part p = (Part) terrainParts.elementAt(i);
            terrainMinY = Math.min(terrainMinY, p.y - p.sy * 0.5f);
        }
        float terrainYShift = (parts.size() > 0 && terrainParts.size() > 0 && terrainMinY != Float.MAX_VALUE)
                ? (partMinY - terrainMinY)
                : 0f;

        float[][] result = new float[all.size()][];
        int visibleCount = 0;
        for (int i = 0; i < all.size(); i++) {
            if (((Part) all.elementAt(i)).visible) visibleCount++;
        }

        float[][] visualSource = new float[visibleCount][];
        float[][] rawTerrain = new float[terrainParts.size()][];
        float[] rawTerrainOcc = new float[terrainParts.size()];
        int visIdx = 0;
        int terIdx = 0;

        for (int i = 0; i < result.length; i++) {
            Part p = (Part) all.elementAt(i);
            float py = p.isTerrain ? (p.y + terrainYShift) : p.y;
            float x = (p.x - cx) * STUD_TO_GAME_UNIT;
            float yOffset = p.isTerrain ? -0.02f : 0.03f;
            float y = (py - baseY) * STUD_TO_GAME_UNIT + yOffset;
            float z = (p.z - cz) * STUD_TO_GAME_UNIT;
            float sx = Math.max(MIN_BLOCK_THICKNESS, p.sx * STUD_TO_GAME_UNIT);
            float sy = Math.max(MIN_BLOCK_THICKNESS, p.sy * STUD_TO_GAME_UNIT);
            float sz = Math.max(MIN_BLOCK_THICKNESS, p.sz * STUD_TO_GAME_UNIT);
            int col = p.color & 0xffffff;

            result[i] = new float[]{x, y, z, sx, sy, sz, col, p.behavior, p.canCollide ? 1 : 0};
            if (p.visible) {
                visualSource[visIdx++] = new float[]{x, y, z, sx, sy, sz, col, p.shape};
            }
            if (p.isTerrain) {
                rawTerrain[terIdx] = new float[]{x, y, z, sx, sy, sz, col, p.shape};
                rawTerrainOcc[terIdx] = p.occupancy;
                terIdx++;
            }
            if (p.spawn && spawnPoint == null) {
                spawnPoint = new float[]{x, y + sy * 0.5f, z};
            }
        }

        if (spawnPoint == null && baseplate != null) {
            spawnPoint = new float[]{0, baseplate.sy * STUD_TO_GAME_UNIT + 0.03f, 0};
        }

        parts.removeAllElements();
        terrainParts.removeAllElements();
        all.removeAllElements();
        baseplate = null;

        visualBlocks = greedyMerge(visualSource);
        terrainBlocks = rawTerrain;
        terrainOccupancies = rawTerrainOcc;
        return result;
    }

    public static float[] spawnPoint() {
        return spawnPoint == null ? null : new float[]{spawnPoint[0], spawnPoint[1], spawnPoint[2]};
    }

    public static float[][] greedyBlocks() {
        return visualBlocks;
    }

    public static float[][] terrainBlocks() {
        return terrainBlocks;
    }

    /** Normalized [0..1] voxel occupancy values aligned with terrainBlocks(). */
    public static float[] terrainOccupancies() {
        return terrainOccupancies;
    }

    public static int waterColor() {
        return terrainWaterColor;
    }

    private static float[][] greedyMerge(float[][] source) {
        if (source == null || source.length == 0) return new float[0][];
        float[][] blocks = source;
        int count = blocks.length, previous;
        do {
            previous = count;
            for (int axis = 0; axis < 3; axis++) {
                quickSort(blocks, 0, count - 1, axis);
                int write = 0;
                for (int read = 0; read < count; read++) {
                    float[] block = blocks[read];
                    if (write > 0 && canMerge(blocks[write - 1], block, axis)) {
                        mergeInto(blocks[write - 1], block, axis);
                    } else {
                        blocks[write++] = block;
                    }
                }
                count = write;
            }
        } while (count < previous);
        if (count == blocks.length) return blocks;
        float[][] merged = new float[count][];
        System.arraycopy(blocks, 0, merged, 0, count);
        return merged;
    }

    private static void quickSort(float[][] blocks, int low, int high, int axis) {
        while (low < high) {
            int left = low, right = high;
            float[] pivot = blocks[(left + right) >>> 1];
            while (left <= right) {
                while (compareForAxis(blocks[left], pivot, axis) < 0) left++;
                while (compareForAxis(blocks[right], pivot, axis) > 0) right--;
                if (left <= right) {
                    float[] swap = blocks[left];
                    blocks[left] = blocks[right];
                    blocks[right] = swap;
                    left++;
                    right--;
                }
            }
            if (right - low < high - left) {
                if (low < right) quickSort(blocks, low, right, axis);
                low = left;
            } else {
                if (left < high) quickSort(blocks, left, high, axis);
                high = right;
            }
        }
    }

    private static int compareForAxis(float[] a, float[] b, int axis) {
        int c = compareInt((int) a[6], (int) b[6]);
        if (c != 0) return c;
        c = compareInt((int) a[7], (int) b[7]);
        if (c != 0) return c;
        int u = (axis + 1) % 3, v = (axis + 2) % 3;
        c = compareInt(q(a[u]), q(b[u]));
        if (c != 0) return c;
        c = compareInt(q(a[3 + u]), q(b[3 + u]));
        if (c != 0) return c;
        c = compareInt(q(a[v]), q(b[v]));
        if (c != 0) return c;
        c = compareInt(q(a[3 + v]), q(b[3 + v]));
        if (c != 0) return c;
        return compareInt(q(a[axis] - a[3 + axis] * 0.5f), q(b[axis] - b[3 + axis] * 0.5f));
    }

    private static int q(float v) {
        return (int) Math.floor(v * 1000.0f + 0.5f);
    }

    private static int compareInt(int a, int b) {
        return a < b ? -1 : (a > b ? 1 : 0);
    }

    private static boolean canMerge(float[] a, float[] b, int axis) {
        if ((int) a[6] != (int) b[6] || (int) a[7] != 1 || (int) b[7] != 1) return false;
        int u = (axis + 1) % 3, v = (axis + 2) % 3;
        if (Math.abs(a[u] - b[u]) > 0.001f || Math.abs(a[v] - b[v]) > 0.001f || Math.abs(a[3 + u] - b[3 + u]) > 0.001f || Math.abs(a[3 + v] - b[3 + v]) > 0.001f) {
            return false;
        }
        float edgeA = a[axis] + a[3 + axis] * 0.5f, otherA = a[axis] - a[3 + axis] * 0.5f;
        float edgeB = b[axis] + b[3 + axis] * 0.5f, otherB = b[axis] - b[3 + axis] * 0.5f;
        return Math.abs(edgeA - otherB) <= 0.001f || Math.abs(edgeB - otherA) <= 0.001f;
    }

    private static void mergeInto(float[] a, float[] b, int axis) {
        float min = Math.min(a[axis] - a[3 + axis] * 0.5f, b[axis] - b[3 + axis] * 0.5f);
        float max = Math.max(a[axis] + a[3 + axis] * 0.5f, b[axis] + b[3 + axis] * 0.5f);
        a[axis] = (min + max) * 0.5f;
        a[3 + axis] = max - min;
    }

    private static boolean isPart(String s) {
        return "Part".equals(s) || "WedgePart".equals(s) || "CornerWedgePart".equals(s)
                || "SpawnLocation".equals(s) || "Seat".equals(s) || "VehicleSeat".equals(s)
                || "TrussPart".equals(s) || "MeshPart".equals(s) || "UnionOperation".equals(s)
                || "PartOperation".equals(s) || "NegateOperation".equals(s);
    }

    private static boolean isTrampolineName(String name) {
        if (name == null) return false;
        String s = name.toLowerCase();
        return s.indexOf("bouncer") >= 0 || s.indexOf("tramp") >= 0 || s.indexOf("jumppad") >= 0
                || s.indexOf("launchpad") >= 0 || s.indexOf("springboard") >= 0;
    }

    private static boolean isScript(String s) {
        return "Script".equals(s) || "LocalScript".equals(s);
    }

    private static int scriptBehavior(String source) {
        if (source == null || source.length() == 0) return 0;
        StringBuffer normalized = new StringBuffer(source.length());
        for (int i = 0; i < source.length(); i++) {
            char c = Character.toLowerCase(source.charAt(i));
            if (c != ' ' && c != '\t' && c != '\r' && c != '\n') normalized.append(c);
        }
        String compact = normalized.toString();
        int result = 0;
        if (compact.indexOf(".health=0") >= 0 || compact.indexOf(":takedamage(") >= 0 || compact.indexOf(":breakjoints(") >= 0) {
            result |= EFFECT_KILL;
        }
        if (compact.indexOf(".sit=true") >= 0 || compact.indexOf(".sit=1") >= 0 || compact.indexOf("changestate(enum.humanoidstatetype.seated)") >= 0) {
            result |= EFFECT_SIT;
        }
        if (compact.indexOf(".velocity=vector3.new(") >= 0 || compact.indexOf(".assemblylinearvelocity=vector3.new(") >= 0 || compact.indexOf(".jumppower=") >= 0) {
            result |= EFFECT_BOUNCE;
        }
        return result;
    }

    private static void applyBinaryScriptBehaviors(Vector classes) {
        boolean hasAnyScript = false;
        for (int c = 0; c < classes.size(); c++) {
            ClassInfo ci = (ClassInfo) classes.elementAt(c);
            if (isScript(ci.name) && ci.sources != null) {
                hasAnyScript = true;
                break;
            }
        }
        if (!hasAnyScript) return;

        Hashtable byRef = new Hashtable(), owner = new Hashtable();
        for (int c = 0; c < classes.size(); c++) {
            ClassInfo ci = (ClassInfo) classes.elementAt(c);
            for (int i = 0; i < ci.refs.length; i++) {
                Integer ref = new Integer(ci.refs[i]);
                owner.put(ref, ci);
                if (ci.parts != null) byRef.put(ref, ci.parts[i]);
            }
        }
        for (int c = 0; c < classes.size(); c++) {
            ClassInfo ci = (ClassInfo) classes.elementAt(c);
            if (!isScript(ci.name) || ci.sources == null) continue;
            for (int i = 0; i < ci.sources.length; i++) {
                int effect = scriptBehavior(ci.sources[i]), parent = ci.parentRefs[i];
                if (effect == 0) continue;
                for (int depth = 0; depth < 12 && parent != 0; depth++) {
                    Part target = (Part) byRef.get(new Integer(parent));
                    if (target != null) {
                        target.behavior |= effect;
                        break;
                    }
                    ClassInfo parentClass = (ClassInfo) owner.get(new Integer(parent));
                    if (parentClass == null) break;
                    int index = refIndex(parentClass.refs, parent);
                    if (index < 0) break;
                    parent = parentClass.parentRefs[index];
                }
            }
        }
    }

    private static int refIndex(int[] refs, int value) {
        for (int i = 0; i < refs.length; i++) if (refs[i] == value) return i;
        return -1;
    }

    private static void readParents(Reader r, Vector classes) throws Exception {
        int version = r.u8();
        if (version != 0) return;
        int count = r.i32();
        if (count < 0 || count > 40000) throw new Exception("RBXL: invalid parent table");
        int[] refs = ints(r, count), parents = ints(r, count);
        Hashtable owners = new Hashtable();
        for (int c = 0; c < classes.size(); c++) {
            ClassInfo ci = (ClassInfo) classes.elementAt(c);
            for (int i = 0; i < ci.refs.length; i++) owners.put(new Integer(ci.refs[i]), new Object[]{ci, new Integer(i)});
        }
        for (int i = 0; i < count; i++) {
            Object[] owner = (Object[]) owners.get(new Integer(refs[i]));
            if (owner != null) {
                ClassInfo ci = (ClassInfo) owner[0];
                ci.parentRefs[((Integer) owner[1]).intValue()] = parents[i];
            }
        }
    }

    private static int brickColor(int id) {
        switch (id) {
            case 1: return 0xf2f3f3;
            case 5: return 0xd7c59a;
            case 9: return 0xe8bac8;
            case 11: return 0x80bbdb;
            case 18: return 0xcc8e69;
            case 21: return 0xc4281c;
            case 22: return 0xc470a0;
            case 23: return 0x0d69ac;
            case 24: return 0xf5cd30;
            case 26: return 0x1b2a35;
            case 27: return 0x6d6e6c;
            case 28: return 0x287f47;
            case 29: return 0xa1c48c;
            case 36: return 0xf3cf9b;
            case 37: return 0x4b974b;
            case 38: return 0xa05f35;
            case 45: return 0xb4d2e4;
            case 101: return 0xda867a;
            case 102: return 0x6e99ca;
            case 104: return 0x6b327c;
            case 105: return 0xe29b40;
            case 106: return 0xda8541;
            case 107: return 0x008f9c;
            case 119: return 0xa4bd47;
            case 125: return 0xeab892;
            case 133: return 0xd5733d;
            case 135: return 0x74869d;
            case 141: return 0x27462d;
            case 151: return 0x789082;
            case 153: return 0x957977;
            case 192: return 0x694028;
            case 194: return 0xa3a2a5;
            case 199: return 0x635f62;
            case 208: return 0xe5e4df;
            case 217: return 0x7c5c46;
            case 226: return 0xfdea8d;
            case 301: return 0x506d54;
            case 305: return 0x527cae;
            case 327: return 0x970000;
            case 330: return 0xff98dc;
            case 332: return 0x750000;
            case 333: return 0xefB838;
            case 1001: return 0xf8f8f8;
            case 1002: return 0xcdcdcd;
            case 1003: return 0x111111;
            case 1004: return 0xff0000;
            case 1005: return 0xffaf00;
            case 1006: return 0xb480ff;
            case 1007: return 0xa34b4b;
            case 1008: return 0xc1be42;
            case 1009: return 0xffff00;
            case 1010: return 0x0000ff;
            case 1011: return 0x002060;
            case 1012: return 0x2154b9;
            case 1013: return 0x04afec;
            case 1014: return 0xaa5500;
            case 1015: return 0xaa00aa;
            case 1016: return 0xff66cc;
            case 1018: return 0x12eed4;
            case 1019: return 0x00ffff;
            case 1020: return 0x00ff00;
            case 1021: return 0x3a7d15;
            case 1022: return 0x7f8e64;
            case 1023: return 0x8c5b9f;
            case 1024: return 0xafddff;
            case 1025: return 0xffc9c9;
            case 1026: return 0xb1a7ff;
            case 1027: return 0x9ff3e9;
            case 1028: return 0xccffcc;
            case 1029: return 0xffffcc;
            case 1030: return 0xffcc99;
            case 1031: return 0x6225d1;
            case 1032: return 0xff00bf;
            default: return 0xa3a2a5;
        }
    }

    private static ClassInfo find(Vector v, int id) throws Exception {
        for (int i = 0; i < v.size(); i++) {
            ClassInfo c = (ClassInfo) v.elementAt(i);
            if (c.id == id) return c;
        }
        throw new Exception("RBXL: property refers to an unknown class");
    }

    private static int[] ints(Reader r, int count) throws Exception {
        r.need(count * 4);
        byte[] x = r.b;
        int base = r.p;
        r.p += count * 4;
        int[] a = new int[count];
        int sum = 0;
        for (int i = 0; i < count; i++) {
            int v = ((x[base + i] & 255) << 24)
                    | ((x[base + count + i] & 255) << 16)
                    | ((x[base + count * 2 + i] & 255) << 8)
                    | (x[base + count * 3 + i] & 255);
            int signed = (v >>> 1) ^ -(v & 1);
            sum += signed;
            a[i] = sum;
        }
        return a;
    }

    private static int[] uints(Reader r, int count) throws Exception {
        r.need(count * 4);
        byte[] x = r.b;
        int base = r.p;
        r.p += count * 4;
        int[] a = new int[count];
        for (int i = 0; i < count; i++) {
            a[i] = ((x[base + i] & 255) << 24)
                    | ((x[base + count + i] & 255) << 16)
                    | ((x[base + count * 2 + i] & 255) << 8)
                    | (x[base + count * 3 + i] & 255);
        }
        return a;
    }

    private static float[] floats(Reader r, int count) throws Exception {
        r.need(count * 4);
        byte[] x = r.b;
        int base = r.p;
        r.p += count * 4;
        float[] f = new float[count];
        for (int i = 0; i < count; i++) {
            int v = ((x[base + i] & 255) << 24)
                    | ((x[base + count + i] & 255) << 16)
                    | ((x[base + count * 2 + i] & 255) << 8)
                    | (x[base + count * 3 + i] & 255);
            int bits = ((v & 1) << 31) | (((v >>> 24) & 255) << 23) | ((v >>> 1) & 0x7fffff);
            f[i] = Float.intBitsToFloat(bits);
        }
        return f;
    }

    private static void readInstances(Reader r, Vector classes) throws Exception {
        int id = r.i32();
        String name = r.str();
        int service = r.u8();
        int n = r.i32();
        if (n < 0 || n > 40000) throw new Exception("RBXL: invalid object count");
        int[] refs = ints(r, n);
        if (service != 0) r.advance(n);
        classes.addElement(new ClassInfo(id, name, refs));
    }

    private static void assignTerrainBlob(TerrainData td, String propName, byte[] blob) {
        if ("SmoothGrid".equals(propName)) td.smoothGrid = blob;
        else if ("Materials".equals(propName)) td.materials = blob;
        else if ("PhysicsGrid".equals(propName)) td.physicsGrid = blob;
        else if ("MaterialColors".equals(propName)) td.materialColors = blob;
    }

    private static void readProperty(Reader r, Vector classes) throws Exception {
        ClassInfo ci = find(classes, r.i32());
        String name = r.str();
        int type = r.u8(), n = ci.refs.length;
        boolean part = isPart(ci.name), script = isScript(ci.name), terrain = "Terrain".equals(ci.name);
        boolean needed = (part && ("Name".equals(name) || "Parent".equals(name) || "CFrame".equals(name)
                || "Size".equals(name) || "size".equals(name) || "Color3uint8".equals(name)
                || "Color".equals(name) || "CanCollide".equals(name) || "Transparency".equals(name)
                || "BrickColor".equals(name) || "shape".equals(name) || "Shape".equals(name)))
                || (script && ("Name".equals(name) || "Source".equals(name) || "Parent".equals(name)))
                || (terrain && ("CFrame".equals(name) || "Size".equals(name) || "size".equals(name)
                || "PhysicsGrid".equals(name) || "SmoothGrid".equals(name)
                || "Materials".equals(name) || "MaterialColors".equals(name) || "WaterColor".equals(name)));
        if (!needed) return;

        if (type == 1 || type == 0x1d || type == 0x1e) {
            boolean wantName = "Name".equals(name) && type == 1 && part;
            boolean wantSource = "Source".equals(name) && script && ci.sources != null;
            boolean wantTerrainBlob = terrain && ci.terrains != null && type == 0x1e;
            for (int i = 0; i < n; i++) {
                if (wantName) ci.parts[i].name = r.str();
                else if (wantSource) ci.sources[i] = r.str();
                else if (wantTerrainBlob) assignTerrainBlob(ci.terrains[i], name, r.rawBlob());
                else r.skipStr();
            }
            return;
        }
        if (type == 0x1f) {
            for (int i = 0; i < n; i++) r.i32();
            return;
        }
        if (type == 0x13) {
            int[] refs = ints(r, n);
            if ("Parent".equals(name)) ci.parentRefs = refs;
            return;
        }
        if (type == 2) {
            r.need(n);
            if ("CanCollide".equals(name) && part) {
                for (int i = 0; i < n; i++) ci.parts[i].canCollide = r.b[r.p + i] != 0;
            }
            r.p += n;
            return;
        }
        if (type == 4) {
            float[] values = floats(r, n);
            if ("Transparency".equals(name) && part) {
                for (int i = 0; i < n; i++) ci.parts[i].visible = values[i] < 1.0f;
            }
            return;
        }
        if (type == 0x0b) {
            int[] values = uints(r, n);
            if ("BrickColor".equals(name) && part) {
                for (int i = 0; i < n; i++) ci.parts[i].color = brickColor(values[i]);
            }
            return;
        }
        if (type == 0x12) {
            int[] values = uints(r, n);
            if (("shape".equals(name) || "Shape".equals(name)) && part) {
                for (int i = 0; i < n; i++) ci.parts[i].shape = values[i];
            }
            return;
        }
        if (type == 0x10 || type == 0x11) {
            int extra = (type == 0x10) ? 36 : 16;
            for (int i = 0; i < n; i++) {
                if (r.u8() == 0) r.advance(extra);
            }
            float[] x = floats(r, n), y = floats(r, n), z = floats(r, n);
            if ("CFrame".equals(name)) {
                if (part && ci.parts != null) {
                    for (int i = 0; i < n; i++) {
                        Part p = ci.parts[i];
                        p.x = x[i];
                        p.y = y[i];
                        p.z = z[i];
                        p.hasFrame = true;
                    }
                } else if (terrain && ci.terrains != null) {
                    for (int i = 0; i < n; i++) {
                        TerrainData td = ci.terrains[i];
                        td.x = x[i];
                        td.y = y[i];
                        td.z = z[i];
                        td.hasFrame = true;
                    }
                }
            }
        } else if (type == 0x0e || type == 0x0c) {
            float[] v0 = floats(r, n), v1 = floats(r, n), v2 = floats(r, n);
            if ("Size".equals(name) || "size".equals(name)) {
                if (part && ci.parts != null) {
                    for (int i = 0; i < n; i++) {
                        Part p = ci.parts[i];
                        p.sx = Math.abs(v0[i]);
                        p.sy = Math.abs(v1[i]);
                        p.sz = Math.abs(v2[i]);
                        p.hasSize = true;
                    }
                } else if (terrain && ci.terrains != null) {
                    for (int i = 0; i < n; i++) {
                        TerrainData td = ci.terrains[i];
                        td.sx = Math.abs(v0[i]);
                        td.sy = Math.abs(v1[i]);
                        td.sz = Math.abs(v2[i]);
                        td.hasSize = true;
                    }
                }
            } else if (part && ci.parts != null && ("Color".equals(name) || "Color3uint8".equals(name))) {
                for (int i = 0; i < n; i++) {
                    ci.parts[i].color = rgb(v0[i], v1[i], v2[i]);
                }
            } else if (terrain && ci.terrains != null && "WaterColor".equals(name)) {
                for (int i = 0; i < n; i++) {
                    ci.terrains[i].waterColor = rgb(v0[i], v1[i], v2[i]);
                }
            }
        } else if (type == 0x1a) {
            r.need(n * 3);
            if (part && ci.parts != null && ("Color3uint8".equals(name) || "Color".equals(name))) {
                int base = r.p;
                for (int i = 0; i < n; i++) {
                    ci.parts[i].color = ((r.b[base + i] & 255) << 16)
                            | ((r.b[base + n + i] & 255) << 8)
                            | (r.b[base + n * 2 + i] & 255);
                }
            }
            r.p += n * 3;
        }
    }

    private static int rgb(float a, float b, float c) {
        return ((int) (clamp(a) * 255) << 16) | ((int) (clamp(b) * 255) << 8) | (int) (clamp(c) * 255);
    }

    private static float clamp(float f) {
        return f < 0 ? 0 : (f > 1 ? 1 : f);
    }

    private static byte[] inflateLz4(byte[] src, int srcStart, int srcLen, int size) throws Exception {
        byte[] dst = new byte[size];
        int si = srcStart, srcEnd = srcStart + srcLen, di = 0;
        while (si < srcEnd) {
            int token = src[si++] & 255, lit = token >>> 4;
            if (lit == 15) {
                int v;
                do {
                    if (si >= srcEnd) throw new Exception("RBXL: invalid LZ4 chunk");
                    v = src[si++] & 255;
                    lit += v;
                } while (v == 255);
            }
            if (si + lit > srcEnd || di + lit > dst.length) throw new Exception("RBXL: invalid LZ4 literals");
            System.arraycopy(src, si, dst, di, lit);
            si += lit;
            di += lit;
            if (si >= srcEnd) break;
            if (si + 2 > srcEnd) throw new Exception("RBXL: invalid LZ4 offset");
            int off = (src[si] & 255) | ((src[si + 1] & 255) << 8);
            si += 2;
            if (off == 0 || off > di) throw new Exception("RBXL: invalid LZ4 back-reference");
            int len = (token & 15) + 4;
            if ((token & 15) == 15) {
                int v;
                do {
                    if (si >= srcEnd) throw new Exception("RBXL: invalid LZ4 match");
                    v = src[si++] & 255;
                    len += v;
                } while (v == 255);
            }
            if (di + len > dst.length) throw new Exception("RBXL: decompressed chunk is too large");
            if (off >= len) {
                System.arraycopy(dst, di - off, dst, di, len);
                di += len;
            } else {
                for (int k = 0; k < len; k++) {
                    dst[di] = dst[di - off];
                    di++;
                }
            }
        }
        if (di != dst.length) throw new Exception("RBXL: LZ4 size mismatch");
        return dst;
    }
}
