FeatureScript 2641;
import(path : "onshape/std/common.fs", version : "2641.0");

// @include logo.fs

// NoteBuddy pendant enclosure for Waveshare ESP32-S3-ePaper-1.54 + 25 x 42 x 10 mm 1S LiPo.
// Frame = Waveshare STEP: PCB X 0..34, Y -4..43.8, Z -1.0..0 (components on +Z),
// display on -Z (glass front Z = -4.5, active area X 3.5..30.5, Y 8.7..35.7).
// Output: "Pendant Shell" (soft pebble front, bezel window, bail loop) and "Pendant Back" (snap-fit domed back).
// No 2x5 header opening (not needed).

annotation { "Feature Type Name" : "NoteBuddy Pendant" }
export const noteBuddyPendant = defineFeature(function(context is Context, id is Id, definition is map)
    precondition
    {
        annotation { "Name" : "Wall thickness" }
        isLength(definition.wall, { (millimeter) : [1.2, 1.8, 3.0] } as LengthBoundSpec);
        annotation { "Name" : "Clearance to board" }
        isLength(definition.clearance, { (millimeter) : [0.1, 0.4, 1.0] } as LengthBoundSpec);
        annotation { "Name" : "Battery bay height" }
        isLength(definition.batteryT, { (millimeter) : [5, 10.5, 15] } as LengthBoundSpec);
        annotation { "Name" : "Corner radius" }
        isLength(definition.cornerR, { (millimeter) : [3, 5, 8] } as LengthBoundSpec);
        annotation { "Name" : "Front edge roundover" }
        isLength(definition.frontR, { (millimeter) : [0.5, 2.6, 3.0] } as LengthBoundSpec);
        annotation { "Name" : "Back edge roundover" }
        isLength(definition.backR, { (millimeter) : [0.5, 1.6, 1.9] } as LengthBoundSpec);
        annotation { "Name" : "Bail hole diameter" }
        isLength(definition.bailHole, { (millimeter) : [2, 3.6, 6] } as LengthBoundSpec);
        annotation { "Name" : "Lid fit gap" }
        isLength(definition.fitGap, { (millimeter) : [0.05, 0.15, 0.5] } as LengthBoundSpec);
        annotation { "Name" : "Show battery (reference)", "Default" : true }
        definition.showBattery is boolean;
        annotation { "Name" : "Exploded view (lift back)", "Default" : false }
        definition.explode is boolean;
    }
    {
        const mm = millimeter;
        const w = definition.wall;
        const c = definition.clearance;
        const r = definition.cornerR;
        const g = definition.fitGap;
        const lidT = 2.0 * mm;

        // Cavity = board envelope + clearance. -X side includes button plungers (X = -0.55).
        const cx0 = -0.55 * mm - c;
        const cx1 = 34 * mm + c;
        const cy0 = -4 * mm - c;
        const cy1 = 43.8 * mm + c;
        const zFront = -4.7 * mm;                     // inside of front plate: 0.2 air to glass
        const zBack = 3.5 * mm + definition.batteryT;  // inside of back (battery bay above tallest SMD at 3.3)
        const lipH = 2.4 * mm;
        const lipT = 1.2 * mm;

        const ox0 = cx0 - w;
        const ox1 = cx1 + w;
        const oy0 = cy0 - w;
        const oy1 = cy1 + w;
        const oz0 = zFront - w;
        const oz1 = zBack + lidT;
        const xMid = (ox0 + ox1) / 2;

        // ---------- Shell: pebble body ----------
        roundedBox(context, id + "outer", ox0, ox1, oy0, oy1, oz0, zBack, r);
        const shell = qCreatedBy(id + "outer", EntityType.BODY);
        opFillet(context, id + "frontRound", { "entities" : edgesOnPlane(shell, oz0), "radius" : definition.frontR });

        // NoteBuddy logo on the face, centred in the flat band under the screen.
        // Window outer edge is at Y = 22.2 - (28.2/2 + w); the front roundover takes frontR off the bottom edge.
        const logoY0 = oy0 + definition.frontR;
        const logoY1 = 22.2 * mm - (28.2 * mm / 2 + w);
        // Fixed 8 mm: the groove outline is traced at this size (trace_image.py --sizes) for a true 0.5 mm line.
        engraveOutline(context, id + "logoFront", shell, plane(vector(17.0 * mm, (logoY0 + logoY1) / 2, oz0), vector(0, 0, -1), vector(-1, 0, 0)), 8 * mm, 0.4 * mm,
            LOGO_GROOVE_8_OUT, LOGO_GROOVE_8_IN, LOGO_DETAIL_BOLD);

        // Bail loop on top (+Y), hole axis along X so the face hangs toward the viewer
        const bailZ = (oz0 + zBack) / 2;
        const bailR = definition.bailHole / 2 + 2.0 * mm;
        const bailY = oy1 + definition.bailHole / 2 + 0.6 * mm;
        fCylinder(context, id + "bail", { "bottomCenter" : vector(xMid - 2.0 * mm, bailY, bailZ), "topCenter" : vector(xMid + 2.0 * mm, bailY, bailZ), "radius" : bailR });
        opFillet(context, id + "bailRound", { "entities" : qCreatedBy(id + "bail", EntityType.EDGE), "radius" : 1.2 * mm });
        join(context, id + "bailU", shell, qCreatedBy(id + "bail", EntityType.BODY));
        fCylinder(context, id + "bailHole", { "bottomCenter" : vector(xMid - 5 * mm, bailY, bailZ), "topCenter" : vector(xMid + 5 * mm, bailY, bailZ), "radius" : definition.bailHole / 2 });
        cut(context, id + "bailHoleS", shell, qCreatedBy(id + "bailHole", EntityType.BODY));

        // Cavity corner R2.4: 1.47 mm of wall through each corner (R1.9 left 1.26) while the PCB's R1.5 corners,
        // 0.4 mm off the walls, clear by 0.19 mm on the diagonal. The full concentric R3.2 would hit them.
        const cr = 2.4 * mm;
        roundedBox(context, id + "cav", cx0, cx1, cy0, cy1, zFront, zBack + 1 * mm, cr);
        cut(context, id + "cavS", shell, qCreatedBy(id + "cav", EntityType.BODY));

        // Solid corner blocks between the front plate and the PCB (Z zFront..-1.0), tying each standoff into both walls.
        // Clear of the display glass (Y -0.52..38.1) and everything else on the board's front side.
        const cornerBlk = [[cx0, 3.0 * mm, cy0, -2.3 * mm], [31.0 * mm, cx1, cy0, -2.3 * mm], [cx0, 3.0 * mm, 41.7 * mm, cy1], [31.0 * mm, cx1, 41.7 * mm, cy1]];
        for (var i = 0; i < size(cornerBlk); i += 1)
        {
            const cb = cornerBlk[i];
            fCuboid(context, id + ("cornerBlk" ~ i), { "corner1" : vector(cb[0], cb[2], zFront - 0.01 * mm), "corner2" : vector(cb[1], cb[3], -1.0 * mm) });
            join(context, id + ("cornerBlkU" ~ i), shell, qCreatedBy(id + ("cornerBlk" ~ i), EntityType.BODY));
        }

        // Display window, tapered from 28.2 at the glass to 28.2 + 2w at the face
        const win = 28.2 * mm;
        taperedWindow(context, id + "win", 17.0 * mm, 22.2 * mm, win, win + 2 * w, oz0 - 0.01 * mm, zFront + 0.01 * mm);
        cut(context, id + "winS", shell, qCreatedBy(id + "win", EntityType.BODY));

        // PCB standoffs: front plate -> PCB front face (Z = -1.0), hidden M2 self-tap from inside
        const holes = [[3.0, -2.3], [31.0, -2.3], [3.0, 41.7], [31.0, 41.7]];
        for (var i = 0; i < size(holes); i += 1)
        {
            const x = holes[i][0] * mm;
            const y = holes[i][1] * mm;
            fCylinder(context, id + ("post" ~ i), { "bottomCenter" : vector(x, y, zFront - 0.01 * mm), "topCenter" : vector(x, y, -1.0 * mm), "radius" : 1.6 * mm });
            join(context, id + ("postU" ~ i), shell, qCreatedBy(id + ("post" ~ i), EntityType.BODY));
            fCylinder(context, id + ("pilot" ~ i), { "bottomCenter" : vector(x, y, -4.0 * mm), "topCenter" : vector(x, y, -0.9 * mm), "radius" : 0.8 * mm });
            cut(context, id + ("pilotS" ~ i), shell, qCreatedBy(id + ("pilot" ~ i), EntityType.BODY));
        }

        // Bottom wall (-Y): USB-C (centre X 16.98, Z 0) and microphone port
        slotY(context, id + "usb", 16.98 * mm, 0 * mm, 9.8 * mm, 4.0 * mm, oy0 - 1 * mm, cy0 + 1 * mm);
        cut(context, id + "usbS", shell, qCreatedBy(id + "usb", EntityType.BODY));
        fCylinder(context, id + "mic", { "bottomCenter" : vector(26.3 * mm, oy0 - 1 * mm, 0.5 * mm), "topCenter" : vector(26.3 * mm, cy0 + 1 * mm, 0.5 * mm), "radius" : 0.7 * mm });
        cut(context, id + "micS", shell, qCreatedBy(id + "mic", EntityType.BODY));

        // Left wall (-X): micro SD slot (card centre Y 28.66, Z ~0.6)
        slotX(context, id + "sd", 28.66 * mm, 0.6 * mm, 12.6 * mm, 2.4 * mm, ox0 - 1 * mm, cx0 + 1 * mm);
        cut(context, id + "sdS", shell, qCreatedBy(id + "sd", EntityType.BODY));

        // Speaker slot in the PCB's top-edge notch (X 6.1..27.9, Y 39.0..43.8; inner step to Y 38.1 at X 9.25..24.75).
        // Speaker stands on edge between a front-plate rib and the +Y wall, slid in from the back like the stock case.
        // Channel X 7.5..26.5 (19.0), Y 39.4..cy1 (4.8), Z zFront..3.4 (under the battery, which reaches Y 41.2 from Z 3.5).
        const spkZ0 = zFront - 0.01 * mm;
        const spkZ1 = 3.4 * mm;
        fCuboid(context, id + "spkRib", { "corner1" : vector(9.65 * mm, 38.4 * mm, spkZ0), "corner2" : vector(24.35 * mm, 39.4 * mm, spkZ1) });
        join(context, id + "spkRibU", shell, qCreatedBy(id + "spkRib", EntityType.BODY));
        // End stops sit on the front plate short of the +Y wall so they never meet the grille slots cut through it.
        const spkStopX = [[6.5, 7.5], [26.5, 27.5]];
        for (var k = 0; k < size(spkStopX); k += 1)
        {
            fCuboid(context, id + ("spkStop" ~ k), { "corner1" : vector(spkStopX[k][0] * mm, 40.0 * mm, spkZ0), "corner2" : vector(spkStopX[k][1] * mm, 42.8 * mm, spkZ1) });
            join(context, id + ("spkStopU" ~ k), shell, qCreatedBy(id + ("spkStop" ~ k), EntityType.BODY));
        }

        // Top wall (+Y): speaker grille split either side of the bail, tapering slot heights, centred on the speaker slot
        const spkX = [-10.4, -8.2, -6.0, 6.0, 8.2, 10.4];
        const spkH = [2.6, 3.8, 5.0, 5.0, 3.8, 2.6];
        for (var k = 0; k < size(spkX); k += 1)
        {
            slotY(context, id + ("spk" ~ k), xMid + spkX[k] * mm, -0.6 * mm, 1.1 * mm, spkH[k] * mm, cy1 - 1 * mm, oy1 + 1 * mm);
            cut(context, id + ("spkS" ~ k), shell, qCreatedBy(id + ("spk" ~ k), EntityType.BODY));
        }

        // Left wall buttons: raised pill keys on a flexure cut from the wall, hinged at the +Z end.
        // Y 5.5 = PWR (GPIO18, power icon), Y 16.0 = BOOT (GPIO0, record icon). Viewed from outside, +Y is up.
        const btnY = [16.0, 5.5];
        const zc = 1.4 * mm;       // switch plunger centre (Z)
        const kW = 5.6 * mm;       // key size along Y
        const kH = 8.4 * mm;       // key size along Z
        const gap = 0.5 * mm;      // flexure slot around the key
        const capH = 0.6 * mm;     // raised cap height
        const eng = 0.35 * mm;     // icon engrave depth
        const face = ox0 - capH;   // cap outer face (X)
        for (var b = 0; b < size(btnY); b += 1)
        {
            const yc = btnY[b] * mm;
            // Hinge on the front-face (-Z) side so it prints from the first layers when the shell is printed face-down;
            // free end toward the back. Plunger sits 4.4 mm from the hinge for an easy press.
            const zp = zc - 1.0 * mm;   // key centre
            const hz = zp - kH / 2;     // hinge edge

            // Slot ring around the key, bridged at the hinge
            slotX(context, id + ("kO" ~ b), yc, zp, kW + 2 * gap, kH + 2 * gap, ox0 - 1 * mm, cx0 + 1 * mm);
            slotX(context, id + ("kI" ~ b), yc, zp, kW, kH, ox0 - 2 * mm, cx0 + 2 * mm);
            cut(context, id + ("kR" ~ b), qCreatedBy(id + ("kO" ~ b), EntityType.BODY), qCreatedBy(id + ("kI" ~ b), EntityType.BODY));
            fCuboid(context, id + ("kH" ~ b), { "corner1" : vector(ox0 - 2 * mm, yc - 1.6 * mm, hz - gap - 1 * mm), "corner2" : vector(cx0 + 2 * mm, yc + 1.6 * mm, hz + 1 * mm) });
            cut(context, id + ("kRH" ~ b), qCreatedBy(id + ("kO" ~ b), EntityType.BODY), qCreatedBy(id + ("kH" ~ b), EntityType.BODY));
            cut(context, id + ("kS" ~ b), shell, qCreatedBy(id + ("kO" ~ b), EntityType.BODY));

            // Inward nub, 0.15 mm short of the plunger (switch face X = -0.55)
            fCuboid(context, id + ("nub" ~ b), { "corner1" : vector(cx0 - 0.01 * mm, yc - 1.2 * mm, zc - 1.2 * mm), "corner2" : vector(-0.70 * mm, yc + 1.2 * mm, zc + 1.2 * mm) });
            join(context, id + ("nubU" ~ b), shell, qCreatedBy(id + ("nub" ~ b), EntityType.BODY));

            // Raised pill cap with rounded rim
            slotX(context, id + ("cap" ~ b), yc, zp, kW - 0.3 * mm, kH - 0.3 * mm, face, ox0 + 0.01 * mm);
            opFillet(context, id + ("capRim" ~ b), { "entities" : qCoincidesWithPlane(qCreatedBy(id + ("cap" ~ b), EntityType.EDGE), plane(vector(face, 0 * mm, 0 * mm), vector(-1, 0, 0))), "radius" : 0.35 * mm });
            join(context, id + ("capU" ~ b), shell, qCreatedBy(id + ("cap" ~ b), EntityType.BODY));

            // Engraved icon, centred on the cap
            const ic = id + ("icon" ~ b);
            const x0 = face - 0.1 * mm;
            const x1 = face + eng;
            if (b == 1)
            {
                // Power: open ring (gap at top) + vertical stroke
                ringX(context, ic + "ring", yc - 0.2 * mm, zp, 1.65 * mm, 1.2 * mm, x0, x1);
                fCuboid(context, ic + "gap", { "corner1" : vector(x0 - 0.1 * mm, yc + 0.1 * mm, zp - 0.75 * mm), "corner2" : vector(x1 + 0.1 * mm, yc + 2.5 * mm, zp + 0.75 * mm) });
                cut(context, ic + "gapS", qCreatedBy(ic + "ring" + "o", EntityType.BODY), qCreatedBy(ic + "gap", EntityType.BODY));
                slotX(context, ic + "bar", yc + 0.75 * mm, zp, 2.3 * mm, 0.45 * mm, x0, x1);
                cut(context, ic + "S", shell, qUnion([qCreatedBy(ic + "ring" + "o", EntityType.BODY), qCreatedBy(ic + "bar", EntityType.BODY)]));
            }
            else
            {
                // Record: ring + centre dot
                ringX(context, ic + "ring", yc, zp, 1.9 * mm, 1.45 * mm, x0, x1);
                fCylinder(context, ic + "dot", { "bottomCenter" : vector(x0, yc, zp), "topCenter" : vector(x1, yc, zp), "radius" : 0.95 * mm });
                cut(context, ic + "S", shell, qUnion([qCreatedBy(ic + "ring" + "o", EntityType.BODY), qCreatedBy(ic + "dot", EntityType.BODY)]));
            }
        }

        // ---------- Back ----------
        roundedBox(context, id + "plate", ox0, ox1, oy0, oy1, zBack, oz1, r);
        const lid = qCreatedBy(id + "plate", EntityType.BODY);
        opFillet(context, id + "backRound", { "entities" : edgesOnPlane(lid, oz1), "radius" : definition.backR });
        roundedBox(context, id + "lip", cx0 + g, cx1 - g, cy0 + g, cy1 - g, zBack - lipH, zBack + 0.1 * mm, cr - g);
        roundedBox(context, id + "lipCut", cx0 + g + lipT, cx1 - g - lipT, cy0 + g + lipT, cy1 - g - lipT, zBack - lipH - 1 * mm, zBack, max(cr - g - lipT, 0.3 * mm));
        cut(context, id + "lipS", qCreatedBy(id + "lip", EntityType.BODY), qCreatedBy(id + "lipCut", EntityType.BODY));
        join(context, id + "lipU", lid, qCreatedBy(id + "lip", EntityType.BODY));

        // NoteBuddy logo engraved on the back, centred behind the display
        engraveOutline(context, id + "logoBack", lid, plane(vector(17.0 * mm, 22.2 * mm, oz1), vector(0, 0, 1), vector(1, 0, 0)), 22 * mm, 0.5 * mm,
            LOGO_GROOVE_22_OUT, LOGO_GROOVE_22_IN, LOGO_DETAIL);

        // Snap bumps on lip long sides + matching grooves in shell walls.
        // Bump: half-round r0.6 centred on the lip face -> 0.45 mm bite past the wall face (x = cx).
        // Groove: r0.8 centred on the wall face -> 0.8 mm deep, 1.6 mm tall, leaves 1.0 mm of wall behind it.
        const snapZ = zBack - lipH / 2;
        const snapY = [8 * mm, 32 * mm];
        for (var s = 0; s < size(snapY); s += 1)
        {
            for (var side = 0; side < 2; side += 1)
            {
                const xw = side == 0 ? cx0 + g : cx1 - g;
                const xc = side == 0 ? cx0 : cx1;
                ridge(context, id + ("bump" ~ s ~ side), xw, snapY[s], snapZ, 0.6 * mm, 6 * mm);
                join(context, id + ("bumpU" ~ s ~ side), lid, qCreatedBy(id + ("bump" ~ s ~ side), EntityType.BODY));
                ridge(context, id + ("groove" ~ s ~ side), xc, snapY[s], snapZ, 0.8 * mm, 7 * mm);
                cut(context, id + ("grooveS" ~ s ~ side), shell, qCreatedBy(id + ("groove" ~ s ~ side), EntityType.BODY));
            }
        }

        // Battery locating ribs on back around 25 x 42 pack at X 0.4..25.6, Y -1.0..41.4 (above header, Z > 9)
        const bx0 = 0.4 * mm;
        const bx1 = 25.6 * mm;
        const by0 = -1.0 * mm;
        const by1 = 41.4 * mm;
        const rz0 = zBack - 3.0 * mm;
        fCuboid(context, id + "ribR", { "corner1" : vector(bx1, by0 + 4 * mm, rz0), "corner2" : vector(bx1 + 1.0 * mm, by1 - 4 * mm, zBack + 0.01 * mm) });
        fCuboid(context, id + "ribB", { "corner1" : vector(bx0 + 4 * mm, by0 - 1.0 * mm, rz0), "corner2" : vector(bx1 - 4 * mm, by0, zBack + 0.01 * mm) });
        fCuboid(context, id + "ribT", { "corner1" : vector(bx0 + 4 * mm, by1, rz0), "corner2" : vector(bx1 - 4 * mm, by1 + 1.0 * mm, zBack + 0.01 * mm) });
        join(context, id + "ribU", lid, qUnion([qCreatedBy(id + "ribR", EntityType.BODY), qCreatedBy(id + "ribB", EntityType.BODY), qCreatedBy(id + "ribT", EntityType.BODY)]));

        // Fingernail pry notch at the seam, bottom wall
        fCylinder(context, id + "pry", { "bottomCenter" : vector(6.5 * mm, oy0 - 1 * mm, zBack), "topCenter" : vector(6.5 * mm, oy0 + 0.8 * mm, zBack), "radius" : 1.2 * mm });
        cut(context, id + "pryS", qUnion([shell, lid]), qCreatedBy(id + "pry", EntityType.BODY));

        setProperty(context, { "entities" : shell, "propertyType" : PropertyType.NAME, "value" : "Pendant Shell" });
        setProperty(context, { "entities" : lid, "propertyType" : PropertyType.NAME, "value" : "Pendant Back" });
        if (definition.explode)
            opTransform(context, id + "explode", { "bodies" : lid, "transform" : transform(vector(0, 0, 25) * mm) });

        // Reference model of the 1100 mAh LiPo (25 x 42 x 10 mm pouch), sitting in the bay between the lid ribs.
        // Protection-PCB end faces +Y; lead exits toward the MX1.25 battery socket at X 30..34.
        if (definition.showBattery)
        {
            const bat = id + "battery";
            fCuboid(context, bat, { "corner1" : vector(0.5 * mm, -0.8 * mm, 3.5 * mm), "corner2" : vector(25.5 * mm, 41.2 * mm, 13.5 * mm) });
            opFillet(context, bat + "soft", { "entities" : qOwnedByBody(qCreatedBy(bat, EntityType.BODY), EntityType.EDGE), "radius" : 1.5 * mm });
            setProperty(context, { "entities" : qCreatedBy(bat, EntityType.BODY), "propertyType" : PropertyType.NAME, "value" : "Battery 1100mAh (reference)" });
            setProperty(context, { "entities" : qCreatedBy(bat, EntityType.BODY), "propertyType" : PropertyType.APPEARANCE, "value" : color(0.85, 0.55, 0.15) });
        }
    });

// @include helpers
