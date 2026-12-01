# kompressor

純 Kotlin で書いた Zstandard (zstd) の**展開 (伸長) 専用**ライブラリです。圧縮はできず、zstd 以外の形式 (gzip・brotli など) にも対応していません。

ネイティブコード (JNI) を使わないので、Android アプリに入れても ABI ごとの `.so` が増えず、R8 の keep ルールも要りません。JVM 17 のバイトコードなので、Android と JVM で動きます。

モジュールは次の 2 つです。

| モジュール | 内容 | 依存 |
|---|---|---|
| `kompressor-zstd` | Zstandard (zstd) の展開 ([RFC 8878](https://www.rfc-editor.org/rfc/rfc8878)) | Kotlin 標準ライブラリのみ |
| `kompressor-zstd-okhttp` | OkHttp で `Content-Encoding: zstd` の応答を展開する | `kompressor-zstd`、OkHttp 5.2 以降 |

## 使い方

### zstd の展開

```kotlin
import io.github.hamtit.kompressor.zstd.Zstd
import io.github.hamtit.kompressor.zstd.ZstdInputStream

// 一度に展開する
val bytes: ByteArray = Zstd.decompress(compressed)

// ストリームで展開する (ブロック (最大 128 KiB) ごとに出力するので、入力を全部受け取る前から読める)
ZstdInputStream(file.inputStream().buffered()).use { input ->
    input.copyTo(output)
}
```

- 連結されたフレームは順に展開し、スキップ可能フレームは読み飛ばします。
- 壊れたデータ・途中で切れたデータ・チェックサムの不一致は `ZstdException` (`IOException` のサブクラス) になります。
- フレームが要求するウィンドウ (一致を参照できる距離) が `maxWindowSize` (既定 128 MiB、参照実装の既定と同じ) より大きいと展開しません。
- 辞書は `ZstdDictionary(bytes)` で渡します。`zstd --train` で作った形式の辞書と、ただのバイト列 (raw content) の両方を読めます。
- `ZstdInputStream` はスレッドセーフではありません。

### OkHttp

```kotlin
import io.github.hamtit.kompressor.zstd.okhttp.ZstdDecompression
import okhttp3.CompressionInterceptor
import okhttp3.Gzip

val client = OkHttpClient.Builder()
    .addInterceptor(CompressionInterceptor(ZstdDecompression(), Gzip))
    .build()
```

`Accept-Encoding: zstd, gzip` を付けてリクエストし、`Content-Encoding: zstd` の応答を展開します。OkHttp の `okhttp-zstd` (`okhttp3.zstd.Zstd`) の代わりにそのまま使えます。`ZstdDecompression(maxWindowSize = 8 shl 20)` のように、受け付けるウィンドウの大きさを [RFC 9659](https://www.rfc-editor.org/rfc/rfc9659) の上限 (8 MiB) に絞ることもできます。

## 依存関係への追加

[リリース](https://github.com/hamtit/kompressor/releases) に jar を添付しています。Gradle なら ivy リポジトリとしてリリースから直接取れます。jar だけを取るので依存関係の情報が無く、`kompressor-zstd-okhttp` を使うときは `kompressor-zstd` も並べて書いてください (OkHttp はアプリ側で追加します)。

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        ivy("https://github.com/hamtit/kompressor/releases/download") {
            patternLayout { artifact("v[revision]/[artifact]-[revision](-[classifier]).[ext]") }
            metadataSources { artifact() }
            content {
                includeModule("io.github.hamtit", "kompressor-zstd")
                includeModule("io.github.hamtit", "kompressor-zstd-okhttp")
            }
        }
    }
}

// build.gradle.kts
dependencies {
    implementation("io.github.hamtit:kompressor-zstd:<バージョン>")
    implementation("io.github.hamtit:kompressor-zstd-okhttp:<バージョン>")
}
```

ソースから使う場合は、このリポジトリを clone して Gradle の composite build (`includeBuild`) で `:zstd`・`:zstd-okhttp` を参照してください。

```kotlin
// settings.gradle.kts
includeBuild("../kompressor") {
    dependencySubstitution {
        substitute(module("io.github.hamtit:kompressor-zstd")).using(project(":zstd"))
        substitute(module("io.github.hamtit:kompressor-zstd-okhttp")).using(project(":zstd-okhttp"))
    }
}
```

## 対応している機能 (zstd)

- RFC 8878 のフレーム形式の展開: Raw・RLE・圧縮ブロック、リテラル (Raw・RLE・Huffman、1/4 ストリーム、前のブロックの Huffman 表の再利用)、シーケンス (既定の表・RLE・FSE・前のブロックの表の再利用)、繰り返しオフセット
- フレームの連結、スキップ可能フレーム、内容の大きさ (Frame_Content_Size) の確認、XXH64 のチェックサムの確認
- 1 KiB から 128 MiB (設定で変更可) までのウィンドウ、long distance matching (`--long`) で圧縮したデータ
- 辞書 (zstd 形式の辞書と raw content の辞書)

### 対応していないもの

- 圧縮
- マジックナンバーの無いフレーム (`ZSTD_f_zstd1_magicless`)

## 正確さ

テスト (`./gradlew test`) では、参照実装の libzstd ([zstd-jni](https://github.com/luben/zstd-jni) 経由。テストだけの依存です) で圧縮したデータを展開して元のデータと比べます。

- 5 種類のデータ (文章・乱数・偏りのあるバイト列・繰り返しの多いバイト列・それらの混在) × 0 B〜600 KB × 圧縮レベル -7〜22
- チェックサム・内容の大きさの有無、ウィンドウ 1 KiB〜16 MiB、long distance matching、ストリームでの圧縮 (途中の flush を含む)、フレームの連結とスキップ可能フレーム
- 学習した辞書・raw content の辞書
- 設定をランダムに選んだ 150 件
- 展開は一度に展開する場合と、入力を 7 バイトずつ渡してストリームで読む場合の両方

壊れたデータについては、圧縮データのバイトを書き換えたもの・途中で切ったもの・フレームヘッダーの後をランダムにしたものを展開し、`ZstdException` 以外の例外や無限ループにならないことを確かめています (手元では `-Pkompressor.fuzzScale=60` で約 70 万件)。

## 性能

Linux x86-64 (4 コア) の JVM (OpenJDK 21) で、このライブラリの `Zstd.decompress` と、同じマシンの zstd 1.5.5 (`zstd -b`、C の参照実装) の展開の速さを比べた結果です。このライブラリの値は 15〜30 回の中央値で、測ったマシンは負荷の揺れが大きく 10〜20% 程度ぶれます。

| データ | 圧縮後 | このライブラリ | zstd 1.5.5 |
|---|---:|---:|---:|
| JavaScript 30 MB (レベル 3) | 5.0 MB | 91 ms (330 MB/s) | 19 ms (1580 MB/s) |
| 英単語の文章 20 MB (レベル 3) | 3.3 MB | 78 ms (257 MB/s) | 13 ms (1500 MB/s) |
| JavaScript 100 KB (レベル 3) | 32 KB | 0.4 ms (240 MB/s) | |

C の参照実装の 1/5 程度の速さです。HTTP の応答のような数百 KB 程度のデータなら 1 ms 前後で展開できます。Android の ART では JVM (HotSpot) より遅くなる傾向があります。

メモリは、ブロックの入力とリテラルの作業領域 (合わせて 256 KiB) と、出力を置くウィンドウのバッファです。ウィンドウのバッファは出力した量に合わせて大きくし、最大で「フレームのウィンドウの大きさ (と辞書の大きさ) + 最大ブロック + その 1/4 程度」になります。大きなウィンドウを宣言していても、出力が小さければその分しか確保しません。

## 開発

```sh
./gradlew test                     # テスト (libzstd との比較を含む)
./gradlew :cli:installDist
cli/build/install/kompressor/bin/kompressor zstd-decompress in.zst out
cli/build/install/kompressor/bin/kompressor zstd-bench in.zst --iterations 20
```

### バージョンとリリース

バージョンは `gradle.properties` の `version` だけで決まります。上げて `main` にマージすると、CI (`.github/workflows/ci.yml`) が `v<version>` のタグと GitHub のリリース (各モジュールの jar・ソースの jar・SHA256SUMS) を作ります。同じバージョンのタグを手で push しても同じようにリリースされます (タグと `gradle.properties` が食い違うと失敗します)。

CI は PR と `main` への push のたびに、警告をエラーにしたコンパイル、Linux arm64 でのビルドとテスト (jar は CPU によらないので、Android 端末と同じ arm64 で 1 回だけ)、jar の中身 (ライセンス・Java 17 のクラス) と、jar で zstd コマンドの出力を展開できることの確認を行います。

## 謝辞

- [RFC 8878](https://www.rfc-editor.org/rfc/rfc8878) (Zstandard Compression and the application/zstd Media Type): 形式の仕様と、既定の分布・長さの表
- [zstd](https://github.com/facebook/zstd) (BSD-3-Clause OR GPL-2.0, Copyright (c) Meta Platforms, Inc. and affiliates): 参照実装。テストでの比較に使っています

## ライセンス

BSD-3-Clause ([LICENSE](LICENSE))。jar の `META-INF` にも入っています。
