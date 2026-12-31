# Seal mode

Seal mode turns the phone app into the reader for a physical tamper seal: a
window of loose coloured beads that are held still while a case is shut and
tumble when it is opened. You photograph the window when you close the case,
photograph it again when you come back, and the app tells you whether the
pattern is the same.

The idea is the same as glitter nail polish on a screw head: a pattern that is
cheap to make, easy to photograph and impractical to put back by hand.

## Using it

1. **Seals → New seal.** Name it and photograph the window. The app finds the
   four corner marks, straightens the window, and stores it as the reference.
   It shows you the straightened area; that area is what will be compared.
2. **Seals → Check** when you return. The app straightens the new photo the
   same way and compares the two cell by cell (a 40 × 40 grid).
3. Read the result:

   | Result | Meaning |
   | --- | --- |
   | **INTACT** | Every cell matches the reference. |
   | **LOOK CLOSER** | A few isolated cells differ, outlined in red. Could be one bead, could be a reflection. Flip between Reference and Current to compare by eye, or retake. |
   | **CHANGED** | A cluster of cells, or many cells, differ. |
   | **RETAKE THE PHOTO** | Glare or blur made the photo unusable. Nothing is logged. |
   | **REFERENCE NOT TRUSTED** | The stored reference no longer matches the hash and signature recorded when the seal was made. |

Each decisive check is added to the seal's log. When a check is not INTACT the
check photo and the marked-up result are kept alongside the seal.

Photos can also be imported from the gallery instead of taken in the app.

For a good photo: all four marks in view, the window filling most of the
frame, no flash, and no reflection of a lamp or window on the glass. The phone
does not need to be square-on or the same way up as last time.

## What the case has to provide

The app lines two photos up using four printed marks, so the case design
decides how reliable the reading can be.

### Corner marks

- **Shape:** a solid black square inside a white ring inside a black ring,
  7 : 5 : 3 units across, like the corner of a QR code. Concentric circles in
  the same proportions also work. [`seal-corner-mark.svg`](seal-corner-mark.svg)
  is one mark at real size (10.5 mm).
- **Quiet zone:** each mark sits on a white patch at least one unit wider than
  the mark on every side. A mark printed straight onto a dark case is not found.
- **Four identical marks,** one at each corner of the bead window, all the same
  size, flat, matte and high-contrast. No "this way up" mark is needed: the app
  tries all four orientations.
- **Size:** roughly a tenth of the distance between marks (10 mm marks for a
  100 mm window is a good start), and clearly larger than a bead.
- **Placement:** everything to be compared must lie inside the rectangle whose
  corners are the *centres* of the four marks. Put the marks just outside the
  window's corners.
- Keep anything else that can shift (a label, a hinge gap, a cable) out of that
  rectangle, or it will read as a change.

### Beads and window

- **Colours:** several clearly different, saturated colours. Matte beads are
  better than glossy ones; the shiny spot on a glossy bead moves with the light.
- **Size:** in simulation, about 25 beads across the marked rectangle gave a
  comfortable margin for spotting a single changed bead, and about 35 across
  still worked with less margin. Fewer, larger beads are safer than many tiny
  ones.
- **One layer.** Stacked beads look different from every angle.
- **Close to the surface.** The marks line the photos up on the surface they
  are printed on. Beads sitting deeper than a few millimetres below it shift
  sideways with the viewing angle; the app corrects for a little of this, not a
  lot.
- **Window:** flat and clear, anti-glare if possible.
- **A real lock.** If the beads can creep while the case is shut, every check
  will be a false alarm. And if the case can be opened gently without the beads
  moving, the seal proves nothing: the mechanism should force them to tumble.

## How it works

1. **Find the marks.** The photo is thresholded against its local brightness
   and searched for a solid dark blob whose centre coincides with the centre of
   a separate dark ring around it. The four largest that form a convex
   quadrilateral are the corners.
2. **Straighten.** The quadrilateral between the mark centres is projected onto
   a 640 × 640 square.
3. **Take out the lighting.** Each pixel is divided by the average brightness
   of its wide neighbourhood, and the two photos' colour balance is matched.
   Brightness then counts for much less than colour in the comparison.
4. **Line up finely.** The best of the four rotations is chosen, then residual
   sideways shift is measured on large blocks and refined per cell.
5. **Compare.** A cell is "changed" when it differs from the reference by more
   than a fraction of the typical difference between two unrelated bead cells
   in that same pair of photos. Cells washed out to white in one photo but not
   the other are set aside as unreadable.

The reference photo and its straightened copy are hashed, and the hashes are
signed with the phone's Android Keystore key (the one that signs Evidence
Packs). Every check re-verifies both before comparing.

## Limits

- The matching has been tested on rendered photos (perspective, lighting,
  white balance, noise, moving highlights, glare, blur, JPEG compression) and
  through Android's image codecs on the JVM. It has **not** yet been tuned
  against photos of a real printed case; expect to adjust the thresholds in
  `SealCompare` once one exists.
- A seal only detects that the pattern changed. It does not stop anyone, and
  it does not help if an attacker can also replace the reference on the phone
  while it is unlocked.
- Seals live on the phone only; they are not yet exported to the desktop.
