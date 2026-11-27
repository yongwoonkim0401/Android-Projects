package com.example.bigspacekeyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 이 키보드가 지키기로 한 배치 불변식을 못 박아 둔다. 레이어에 키를 더하거나 뺄 때 여기가 깨지면
 * 스페이스바가 움직인다는 뜻이다.
 */
class KeyboardLayoutTest {

    private val config = KeyboardConfig()

    /** 툴바를 뺀, 그 레이어가 실제로 그리는 줄들. */
    private fun rows(layer: Layer) =
        KeyboardLayouts.rowsFor(layer, config, Layer.LETTERS, null).drop(1)

    private fun toolbar(clipboard: CharSequence? = null, code: String? = null) =
        KeyboardLayouts.rowsFor(
            Layer.LETTERS, config, Layer.LETTERS, null, clipboard, verificationCode = code
        ).first()

    @Test
    fun `모든 레이어가 툴바 + 4행 + 스페이스바 행`() {
        for (layer in Layer.values()) {
            val all = KeyboardLayouts.rowsFor(layer, config, Layer.LETTERS, null)
            assertEquals("$layer 의 줄 수", 6, all.size)
            assertEquals(
                "$layer 의 툴바 높이",
                KeyboardLayouts.TOOLBAR_ROW_WEIGHT, all.first().heightWeight, 0.001f
            )

            val rows = rows(layer)
            for (index in 0 until 4) {
                assertEquals("$layer 의 ${index}번째 줄 높이", 1f, rows[index].heightWeight, 0.001f)
            }
            assertEquals(
                "$layer 의 스페이스바 줄 높이",
                config.spaceHeightWeight, rows.last().heightWeight, 0.001f
            )
        }
    }

    @Test
    fun `글자 줄은 어느 레이어에서나 10칸`() {
        for (layer in Layer.values()) {
            KeyboardLayouts.rowsFor(layer, config, Layer.LETTERS, null)
                .dropLast(1)
                .forEachIndexed { index, row ->
                    assertEquals("$layer 의 ${index}번째 줄", 10f, row.units, 0.001f)
                }
        }
    }

    @Test
    fun `스페이스바의 위치와 폭이 모든 레이어에서 같다`() {
        for (layer in Layer.values()) {
            val bottom = rows(layer).last()
            val spaceIndex = bottom.keys.indexOfFirst { it.code == KeyCode.SPACE }
            assertTrue("$layer 에 스페이스바가 없다", spaceIndex >= 0)

            // 쌓인 키(subRow 1)는 짝의 칸을 나눠 쓰므로 폭을 두 번 세면 안 된다
            val left = bottom.keys.take(spaceIndex)
                .filter { it.subRow != 1 }.sumOf { it.width.toDouble() }.toFloat()
            val right = bottom.keys.drop(spaceIndex + 1)
                .filter { it.subRow != 1 }.sumOf { it.width.toDouble() }.toFloat()

            assertEquals("$layer 의 왼쪽 칸수", KeyboardLayouts.LEFT_UNITS, left, 0.001f)
            assertEquals("$layer 의 오른쪽 칸수", KeyboardLayouts.RIGHT_UNITS, right, 0.001f)
            assertEquals(
                "$layer 의 스페이스바 폭",
                config.spaceWidthUnits, bottom.keys[spaceIndex].width, 0.001f
            )
        }
    }

    @Test
    fun `스페이스바 양옆은 2단으로 쌓인다`() {
        for (layer in Layer.values()) {
            val bottom = rows(layer).last()
            // Shift와 백스페이스가 윗단에 있다. 슬롯 0만 레이어에 따라 다른데, Shift가 아무
            // 일도 하지 않는 자판에서는 Shift 대신 `@`가 온다.
            assertEquals(
                "$layer 의 윗단",
                listOf(
                    if (layer.isText) KeyCode.SHIFT else '@'.code,
                    ':'.code, '/'.code, '?'.code, KeyCode.BACKSPACE,
                ),
                bottom.keys.filter { it.subRow == 0 }.map { it.code },
            )
            // 윗단과 아랫단은 짝이 맞아야 한다 (스페이스바만 단이 없음)
            assertEquals(
                "$layer 의 아랫단 개수",
                5, bottom.keys.count { it.subRow == 1 },
            )
            assertEquals(1, bottom.keys.count { it.subRow == null })
        }
    }

    @Test
    fun `툴바는 이모지 · 클립보드 · 설정 순서로 어느 레이어에나 있다`() {
        for (layer in Layer.values()) {
            val strip = KeyboardLayouts.rowsFor(layer, config, Layer.LETTERS, null).first()
            assertEquals(
                "$layer 의 툴바",
                listOf(KeyCode.TO_EMOJI, KeyCode.PASTE, KeyCode.SETTINGS),
                strip.keys.map { it.code },
            )
        }
    }

    @Test
    fun `인증번호가 오면 클립보드 자리를 대신 차지한다`() {
        val strip = toolbar(clipboard = "복사해 둔 글", code = "583920")
        assertEquals(
            listOf(KeyCode.TO_EMOJI, KeyCode.PASTE_CODE, KeyCode.SETTINGS),
            strip.keys.map { it.code },
        )
        val paste = strip.keys[1]
        assertEquals("583920", paste.label)
        assertEquals(KeyStyle.CODE, paste.style)
        // Same width either way, so the space bar underneath never moves.
        assertEquals(toolbar(clipboard = "복사해 둔 글").keys[1].width, paste.width, 0.001f)
    }

    @Test
    fun `인증번호가 없으면 평소대로 클립보드가 보인다`() {
        assertEquals(KeyCode.PASTE, toolbar(clipboard = "복사해 둔 글").keys[1].code)
    }

    @Test
    fun `인증번호는 어느 레이어에서나 뜬다`() {
        for (layer in Layer.values()) {
            val strip = KeyboardLayouts.rowsFor(
                layer, config, Layer.LETTERS, null, verificationCode = "112233"
            ).first()
            assertEquals("$layer 의 인증번호 키", KeyCode.PASTE_CODE, strip.keys[1].code)
        }
    }

    @Test
    fun `설정 버튼을 길게 누르면 설정 앱으로 간다`() {
        val settings = toolbar().keys.first { it.code == KeyCode.SETTINGS }
        assertEquals(KeyboardLayouts.SETTINGS_ICON, settings.longPress)
        assertEquals(KeyCode.SETTINGS_APP, settings.longPressCode)
    }

    @Test
    fun `클립보드가 비면 붙여넣기 버튼도 비어 있다`() {
        val paste = toolbar().keys.first { it.code == KeyCode.PASTE }
        assertEquals("", paste.label)
    }

    @Test
    fun `클립보드가 있으면 붙여넣기 버튼에 내용이 보인다`() {
        val paste = toolbar("붙여넣기").keys.first { it.code == KeyCode.PASTE }
        assertEquals("붙여넣기", paste.label)
        // 남는 폭은 전부 미리보기 몫이다
        assertEquals(7.5f, paste.width, 0.001f)
    }

    @Test
    fun `여러 줄 클립보드는 한 줄로 눌러 담는다`() {
        val paste = toolbar("  첫 줄\n\n둘째   줄\t끝  ").keys.first { it.code == KeyCode.PASTE }
        assertEquals("첫 줄 둘째 줄 끝", paste.label)
    }

    /** 52자 = 6줄짜리 분류. 한 번에 4줄만 보이므로 2줄만큼 스크롤할 수 있다. */
    private fun samplePage() = SymbolCatalog.Page(
        "테스트",
        (('a'..'z') + ('A'..'Z')).map { it.toString() },
    )

    private fun gridLabels(page: SymbolCatalog.Page, scrollRow: Int) =
        KeyboardLayouts.rowsFor(Layer.SYMBOL_PAD, config, Layer.LETTERS, page, null, scrollRow)
            .drop(1).dropLast(1)
            .map { row -> row.keys.joinToString("") { it.label } }

    @Test
    fun `분류 하나가 페이지 하나`() {
        val page = samplePage()
        assertEquals(6, page.rowCount)
        assertEquals("테스트", page.label)
    }

    @Test
    fun `스크롤한 만큼 뒤쪽 기호가 보인다`() {
        val page = samplePage()

        // 처음에는 1~4줄 (a~N)
        val top = gridLabels(page, 0)
        assertEquals("abcdefghij", top[0])
        assertEquals("EFGHIJKLMN", top[3])

        // 두 줄 내리면 3~6줄 (u~Z)
        val scrolled = gridLabels(page, 2)
        assertEquals("uvwxyzABCD", scrolled[0])
        assertEquals("OPQRSTUVWX", scrolled[2])
    }

    @Test
    fun `분류 끝의 남는 자리는 빈 칸으로 채운다`() {
        val lastGrid = KeyboardLayouts
            .rowsFor(Layer.SYMBOL_PAD, config, Layer.LETTERS, samplePage(), null, 2)
            .drop(1).dropLast(1).last()

        assertEquals("YZ", lastGrid.keys.joinToString("") { it.label })
        // 남는 자리도 칸은 유지해야 마지막 줄 키가 늘어나지 않는다
        assertEquals(10, lastGrid.keys.size)
        assertEquals(8, lastGrid.keys.count { it.code == KeyCode.NONE })
    }

    @Test
    fun `스크롤해도 줄 수와 칸 수는 그대로다`() {
        for (scrollRow in 0..3) {
            val rows = KeyboardLayouts.rowsFor(
                Layer.SYMBOL_PAD, config, Layer.LETTERS, samplePage(), null, scrollRow
            )
            assertEquals(6, rows.size)
            rows.dropLast(1).forEach { assertEquals(10f, it.units, 0.001f) }
        }
    }

    @Test
    fun `이모지 팔레트는 기호 팔레트와 같은 격자를 쓴다`() {
        val page = samplePage()
        val symbol = KeyboardLayouts
            .rowsFor(Layer.SYMBOL_PAD, config, Layer.LETTERS, page, null, 1)
        val emoji = KeyboardLayouts
            .rowsFor(Layer.EMOJI_PAD, config, Layer.LETTERS, page, null, 1)

        assertEquals(
            symbol.map { row -> row.keys.map { it.code } },
            emoji.map { row -> row.keys.map { it.code } },
        )
    }

    /**
     * 페이지는 언제나 네 줄이다(그래야 스페이스바가 안 움직인다). 설정 개수가 4의 배수가 아니면
     * 마지막 페이지 끝이 빈 줄로 채워지는데, 빈 줄은 **거기에만** 와야 한다 — 중간에 끼면 구멍이다.
     */
    @Test
    fun `설정 패널은 페이지마다 네 줄이고 빈 줄은 맨 끝에만 온다`() {
        assertEquals(KeyboardLayouts.TEXT_ROWS.toInt(), KeyboardSettings.ROWS)
        assertEquals(KeyboardSettings.pageCount, KeyboardSettings.PAGE_NAMES.size)

        val labels = (0 until KeyboardSettings.pageCount).flatMap { page ->
            val rows = KeyboardLayouts
                .rowsFor(Layer.SETTINGS, config, Layer.LETTERS, null, null, 0, page)
                .drop(1).dropLast(1)
            assertEquals("$page 쪽의 줄 수", KeyboardSettings.ROWS, rows.size)
            rows.map { row -> row.keys.first().takeIf { it.code == KeyCode.LABEL }?.label }
        }
        assertEquals(KeyboardSettings.SPECS.map { it.name }, labels.takeWhile { it != null })
        assertTrue("빈 줄 뒤에 설정이 다시 나온다", labels.dropWhile { it != null }.all { it == null })
    }

    @Test
    fun `백스페이스 줄 높이는 반을 기본으로 양쪽 모두 움직일 수 있다`() {
        val spec = KeyboardSettings.SPECS.first { it.name == "백스페이스 줄" }
        assertEquals(0.5f, KeyboardConfig().flankTopRatio, 0.001f)
        assertEquals("50%", spec.valueOf(config))
        assertEquals(0.55f, spec.stepped(config, 1).flankTopRatio, 0.001f)
        assertEquals(0.45f, spec.stepped(config, -1).flankTopRatio, 0.001f)
        // 양 끝을 넘으면 아랫줄(⏎)이 20dp 아래로 내려가므로 거기서 멈춘다
        assertEquals(0.65f, spec.stepped(config, 100).flankTopRatio, 0.001f)
        assertEquals(0.35f, spec.stepped(config, -100).flankTopRatio, 0.001f)
    }

    @Test
    fun `백스페이스 줄 높이를 바꿔도 스페이스바는 그대로다`() {
        val taller = config.copy(flankTopRatio = 0.65f)
        for (layer in Layer.values()) {
            val before = rows(layer).last()
            val after = KeyboardLayouts.rowsFor(layer, taller, Layer.LETTERS, null).drop(1).last()
            assertEquals("$layer 아랫줄 높이", before.heightWeight, after.heightWeight, 0.001f)
            assertEquals(
                "$layer 스페이스바 폭",
                before.keys.first { it.code == KeyCode.SPACE }.width,
                after.keys.first { it.code == KeyCode.SPACE }.width, 0.001f,
            )
        }
    }

    @Test
    fun `설정 한 줄은 이름과 값 그리고 빼기 더하기`() {
        val row = KeyboardLayouts
            .rowsFor(Layer.SETTINGS, config, Layer.LETTERS, null, null, 0, 0)
            .drop(1).first()
        val spec = KeyboardSettings.SPECS.first()

        assertEquals(listOf(spec.name, "−", "+"), row.keys.map { it.label })
        assertEquals(spec.valueOf(config), row.keys.first().trailing)
        // 이름과 값은 글자일 뿐, 눌러도 아무 일이 없어야 한다
        assertTrue(row.keys.first().isInert)
        assertTrue(row.keys.drop(1).none { it.isInert })
    }

    @Test
    fun `설정 페이지를 넘기면 다음 네 가지가 나온다`() {
        val second = KeyboardLayouts
            .rowsFor(Layer.SETTINGS, config, Layer.LETTERS, null, null, 0, 1)
            .drop(1).dropLast(1)
            .map { it.keys.first().label }
        assertEquals(
            KeyboardSettings.SPECS.drop(KeyboardSettings.ROWS).take(KeyboardSettings.ROWS)
                .map { it.name },
            second,
        )
    }

    @Test
    fun `더하기 빼기는 한 눈금씩 움직이고 양 끝에서 멈춘다`() {
        val spec = KeyboardSettings.SPECS.first { it.name == "스페이스바 폭" }
        val start = config.spaceWidthUnits

        assertEquals(start + 0.5f, spec.stepped(config, 1).spaceWidthUnits, 0.001f)
        assertEquals(start - 0.5f, spec.stepped(config, -1).spaceWidthUnits, 0.001f)

        // 끝까지 눌러도 범위를 벗어나지 않는다
        var floor = config
        var ceiling = config
        repeat(30) {
            floor = spec.stepped(floor, -1)
            ceiling = spec.stepped(ceiling, 1)
        }
        assertEquals(spec.stops.first(), floor.spaceWidthUnits, 0.001f)
        assertEquals(spec.stops.last(), ceiling.spaceWidthUnits, 0.001f)
    }

    @Test
    fun `눈금 사이에 있던 값도 가장 가까운 눈금으로 붙는다`() {
        val spec = KeyboardSettings.SPECS.first { it.name == "키 높이" }
        // 0.99 는 눈금이 아니다: 1.00 으로 붙은 뒤 한 칸 올라가야 한다
        val stepped = spec.stepped(config.copy(keyHeightRatio = 0.99f), 1)
        assertEquals(1.05f, stepped.keyHeightRatio, 0.001f)
    }

    @Test
    fun `조절 키 코드는 설정 하나에 짝 하나씩만 쓴다`() {
        val codes = KeyboardSettings.SPECS.indices
            .flatMap { listOf(KeyCode.settingDown(it), KeyCode.settingUp(it)) }
        assertEquals(codes.size, codes.distinct().size)
        // NONE 을 비롯한 다른 명령과 겹치면 안 된다
        assertTrue(codes.all { it <= KeyCode.SETTING_BASE })

        for (index in KeyboardSettings.SPECS.indices) {
            assertEquals(index, KeyCode.settingIndex(KeyCode.settingDown(index)))
            assertEquals(index, KeyCode.settingIndex(KeyCode.settingUp(index)))
            assertEquals(-1, KeyCode.settingSteps(KeyCode.settingDown(index)))
            assertEquals(1, KeyCode.settingSteps(KeyCode.settingUp(index)))
        }
        assertEquals(-1, KeyCode.settingIndex(KeyCode.NONE))
        assertEquals(-1, KeyCode.settingIndex(KeyCode.BACKSPACE))
    }

    /**
     * 백스페이스가 어느 레이어에나 **정확히 하나**. 윗단으로 올라온 뒤 기호 자판과 팔레트에는
     * 원래 자리의 것이 함께 남아 두 개가 될 수 있었다. 둘이면 하나는 반드시 죽은 자리다.
     */
    @Test
    fun `백스페이스는 레이어마다 하나씩만 있다`() {
        for (layer in Layer.values()) {
            val all = rows(layer).flatMap { it.keys }
            assertEquals(
                "$layer 의 백스페이스 개수",
                1, all.count { it.code == KeyCode.BACKSPACE },
            )
            assertEquals(
                "$layer 의 Shift 개수",
                if (layer.isText) 1 else 0, all.count { it.code == KeyCode.SHIFT },
            )
        }
    }

    @Test
    fun `셋째 줄 양 끝은 Shift·백스페이스가 내준 자리다`() {
        for (layer in listOf(Layer.LETTERS, Layer.HANGUL)) {
            val third = rows(layer)[3].keys
            assertEquals("$layer 셋째 줄 왼쪽 끝", '@'.code, third.first().code)
            assertEquals("$layer 셋째 줄 오른쪽 끝", '!'.code, third.last().code)
        }
    }

    @Test
    fun `쉼표와 마침표는 길게 눌러도 그대로다`() {
        val bottom = rows(Layer.LETTERS).last()
        val comma = bottom.keys.first { it.code == ','.code }
        val period = bottom.keys.first { it.code == '.'.code }
        assertEquals(null, comma.longPress)
        assertEquals(null, period.longPress)
    }

    @Test
    fun `한글 자판의 모음은 여덟 개`() {
        val vowels = rows(Layer.HANGUL).drop(1).flatMap { it.keys }
            .filter { it.isPrintable && HangulComposer.JUNG.indexOf(it.code.toChar()) >= 0 }
            .map { it.label }
        assertEquals(listOf("ㅗ", "ㅐ", "ㅔ", "ㅓ", "ㅏ", "ㅣ", "ㅜ", "ㅡ"), vowels)
    }
}
