# Jump3r 1.0.5 (Java LAME 3.98.4 port)

Upstream: https://git.iem.at/sciss/jump3r
Artifact: https://repo.maven.apache.org/maven2/de/sciss/jump3r/1.0.5/
Downloaded binary and matching source JARs are pinned in SHA256SUMS.
LAME core copyright Mark Taylor, Takehiro Tominaga, Robert Hegemann,
Gabriel Bouvigne, Alexander Leidinger and contributors; Java port by Ken Händel,
with Jump3r contributors including Hanns Holger Rutz. See source headers.
LGPL 2 or later; this distribution uses LGPL 2.1 (COPYING.LESSER).

No library source or class is modified. build.sh includes only mp3/ and mpg/
classes; the desktop javax.sound wrapper/CLI is excluded. Pimg's Mp3Encoding
uses the library directly with bounded PCM blocks and finalizes its LAME tag.
The corresponding source JAR, license, original JAR and Pimg source/build
scripts accompany the local test release; rebuild after replacing the library
with a compatible modified version. No global tools or native SDK are needed.
This is a private development/test package, not a public release.
