package com.climapilot.free.midea

import kotlin.math.floor

/**
 * EN: AC command framing (port of midea-msmart frame.py + AC/command.py SetStateCommand) and a
 *     high-level session that discovers, fetches token/key from the cloud, authenticates and sends
 *     control commands. This object only builds/parses byte frames; the socket work lives in MideaLan.
 *
 * DE: AC-Befehls-Framing (Portierung von midea-msmart frame.py + AC/command.py SetStateCommand) sowie
 *     eine High-Level-Sitzung, die Geräte findet, Token/Schlüssel aus der Cloud holt, sich
 *     authentifiziert und Steuerbefehle sendet. Dieses Objekt baut/parst nur Byte-Frames; die
 *     eigentliche Socket-Arbeit liegt in MideaLan.
 */
object MideaAc {
    const val DEVICE_TYPE = 0xAC
    private const val FRAME_CONTROL = 0x02
    private const val FRAME_QUERY = 0x03
    private const val CONTROL_SOURCE = 0x2

    // EN: Operational modes (AC/device.py OperationalMode).
    // DE: Betriebsmodi (AC/device.py OperationalMode).
    const val MODE_AUTO = 1
    const val MODE_COOL = 2
    const val MODE_DRY = 3
    const val MODE_HEAT = 4
    const val MODE_FAN_ONLY = 5

    // EN: Compressor rate-select (throttle) property. Values: 100 = off/full, 75, 50.
    // DE: Kompressor-Drossel-Eigenschaft (rate-select). Werte: 100 = aus/voll, 75, 50.
    const val PROP_RATE_SELECT = 0x0048
    const val RATE_OFF = 100
    // EN: Byte values follow msmart-ng's RateSelect (GEAR_50 = 50, GEAR_75 = 75). Re-measured on a
    //     PortaSplit with the Group-1 compressor-frequency readout + a Shelly plug (issue #9,
    //     2026-07-20): byte 50 is the STRONG throttle (compressor capped ~42 Hz, ~507 W) and byte 75
    //     the mild one (~56 Hz, ~662 W ≈ unthrottled at that demand). An earlier session concluded the
    //     inverse from power alone and swapped these constants — that made the "50 %" button send the
    //     mild throttle, which users noticed as "50 % behaves like 75 %".
    // DE: Byte-Werte folgen msmart-ngs RateSelect (GEAR_50 = 50, GEAR_75 = 75). An einer PortaSplit mit
    //     der Group-1-Kompressorfrequenz + Shelly-Steckdose nachgemessen (Issue #9, 2026-07-20): Byte 50
    //     ist die STARKE Drossel (Kompressor ~42 Hz, ~507 W), Byte 75 die milde (~56 Hz, ~662 W ≈
    //     ungedrosselt bei diesem Bedarf). Eine frühere Session hatte aus der Leistung allein das
    //     Gegenteil gefolgert und die Konstanten vertauscht — dadurch sendete der „50 %"-Knopf die milde
    //     Drossel, von Nutzern bemerkt als „50 % verhält sich wie 75 %".
    const val RATE_GEAR75 = 75   // EN: mild throttle (≈ 75 % compressor power) / DE: milde Drossel (≈ 75 % Kompressorleistung)
    const val RATE_GEAR50 = 50   // EN: strong throttle (≈ 50 % compressor power) / DE: starke Drossel (≈ 50 % Kompressorleistung)

    // EN: Buzzer / prompt-tone property. 0 = silent, 1 = beep. (device.py always sends it.)
    // DE: Eigenschaft für Signalton/Quittungston. 0 = stumm, 1 = Piepton. (device.py sendet sie immer.)
    const val PROP_BUZZER = 0x001A

    // EN: Optional, device-specific feature properties (msmart PropertyId). Each is a SetProperties
    //     toggle (0/1) and is also reported in the B5 capabilities response, so we only show a toggle
    //     when the unit actually supports it.
    // DE: Optionale, gerätespezifische Funktions-Eigenschaften (msmart PropertyId). Jede ist ein
    //     SetProperties-Schalter (0/1) und wird auch im B5-Capabilities-Response gemeldet, sodass wir
    //     einen Schalter nur zeigen, wenn das Gerät die Funktion wirklich unterstützt.
    const val PROP_ANION = 0x021E       // EN: ionizer / air purifier / DE: Ionisierer / Luftreiniger
    const val PROP_SELF_CLEAN = 0x0039  // EN: self-clean cycle / DE: Selbstreinigungs-Zyklus
    const val PROP_OUT_SILENT = 0x00CD  // EN: outdoor-unit silent mode / DE: Leise-Modus des Außengeräts

    private var messageId = 0

    /**
     * EN: Wrap a command payload into a 0xAA AC frame (Frame.tobytes + Command msg-id/crc8).
     * DE: Eine Befehls-Nutzlast in einen 0xAA-AC-Frame verpacken (Frame.tobytes + Command msg-id/crc8).
     */
    private fun frame(frameType: Int, data: ByteArray): ByteArray {
        messageId = (messageId + 1) and 0xFF
        val withId = data + byteArrayOf(messageId.toByte())
        val inner = withId + byteArrayOf(MideaCrypto.crc8(withId).toByte())

        val header = ByteArray(10)
        header[0] = 0xAA.toByte()
        header[1] = (inner.size + 10).toByte()
        header[2] = DEVICE_TYPE.toByte()
        header[8] = 0x00 // protocol version
        header[9] = frameType.toByte()
        val body = header + inner
        val checksum = MideaCrypto.frameChecksum(body.copyOfRange(1, body.size))
        return body + byteArrayOf(checksum.toByte())
    }

    /**
     * EN: Build a SetState control frame (power/mode/temperature/fan/swing/beep/eco in one packet).
     * DE: Einen SetState-Steuer-Frame bauen (Ein-Aus/Modus/Temperatur/Lüfter/Swing/Signalton/Eco in einem Paket).
     *
     * @param tempC EN: target temperature in °C (17–30 primary range). The frame carries a half-degree
     *              bit, but units round the setpoint to whole degrees and report it back rounded, so the
     *              app only ever sends whole degrees (see AcViewModel.snapTemp). /
     *              DE: Zieltemperatur in °C (Hauptbereich 17–30). Der Frame führt ein Halbgrad-Bit mit,
     *              Geräte runden den Sollwert aber auf ganze Grad und melden ihn gerundet zurück — die App
     *              sendet daher nur ganze Grad (siehe AcViewModel.snapTemp).
     * @param fan EN: fan speed 1–100 (custom) or a named value (e.g. 20/40/60/80/100) /
     *            DE: Lüfterstufe 1–100 (frei) oder ein benannter Wert (z. B. 20/40/60/80/100)
     */
    fun buildSetState(
        powerOn: Boolean,
        mode: Int,
        tempC: Double,
        fan: Int,
        swing: Int = 0,
        beep: Boolean = false,
        eco: Boolean = false,
        anion: Boolean = false,
        turbo: Boolean = false,
    ): ByteArray {
        val beepBit = if (beep) 0x40 else 0
        val powerBit = if (powerOn) 0x1 else 0

        val integral = floor(tempC).toInt()
        val fractional = tempC - integral
        var temperature: Int
        var temperatureAlt: Int
        if (integral in 17..30) {
            temperature = (integral - 16) and 0xF
            temperatureAlt = 0
        } else {
            temperature = 0
            temperatureAlt = (integral - 12) and 0x1F
        }
        if (fractional > 0) temperature = temperature or 0x10

        val modeBits = (mode and 0x7) shl 5
        val swingMode = 0x30 or (swing and 0x3F)
        val ecoBit = if (eco) 0x80 else 0
        // EN: Ionizer/purifier lives in the same byte as eco (msmart SetStateCommand: purifier = 0x20). We
        //     MUST carry the current state in every SetState, otherwise each command (temp/mode/scene)
        //     would clear it and silently switch the ionizer off.
        // DE: Ionisierer/Purifier sitzt im selben Byte wie Eco (msmart SetStateCommand: purifier = 0x20).
        //     Wir MÜSSEN den aktuellen Zustand in jedem SetState mitschicken, sonst löscht ihn jeder Befehl
        //     (Temp/Modus/Szene) und schaltet den Ionisierer still aus.
        val purifierBit = if (anion) 0x20 else 0
        // EN: Turbo/boost occupies TWO spots (msmart SetStateCommand): byte 8 bit 5 (alt) AND byte 10
        //     bit 1 — both must be set together or some units ignore the request. Like the ionizer it is
        //     carried in every SetState so other commands don't silently clear it (issue #13).
        // DE: Turbo/Boost belegt ZWEI Stellen (msmart SetStateCommand): Byte 8 Bit 5 (alt) UND Byte 10
        //     Bit 1 — beide müssen zusammen gesetzt werden, sonst ignorieren manche Geräte den Wunsch.
        //     Wie der Ionisierer wird er in jedem SetState mitgeführt, damit andere Befehle ihn nicht
        //     still löschen (Issue #13).
        val turboAltBit = if (turbo) 0x20 else 0
        val turboBit = if (turbo) 0x02 else 0
        val humidity = 40 and 0x7F

        // EN: Fixed 25-byte SetState payload. Each byte's meaning is noted EN/DE on the right.
        // DE: Feste 25-Byte-SetState-Nutzlast. Die Bedeutung jedes Bytes steht rechts EN/DE.
        val data = byteArrayOf(
            0x40,                                            // EN: set-state opcode / DE: SetState-Opcode
            (CONTROL_SOURCE or beepBit or powerBit).toByte(), // EN: source/beep/power / DE: Quelle/Signalton/Ein-Aus
            (temperature or modeBits).toByte(),              // EN: temp + mode / DE: Temperatur + Modus
            (fan and 0xFF).toByte(),                          // EN: fan speed / DE: Lüfterstufe
            0x7F, 0x7F, 0x00,                                 // EN: on/off timer (disabled) / DE: Ein-/Aus-Timer (deaktiviert)
            swingMode.toByte(),                               // EN: swing / DE: Swing (Lamellen)
            turboAltBit.toByte(),                             // EN: follow-me / alt turbo (0x20) / DE: Follow-me / alt. Turbo (0x20)
            (ecoBit or purifierBit).toByte(),                 // EN: eco (0x80) + purifier/ionizer (0x20) / DE: Eco (0x80) + Purifier/Ionisierer (0x20)
            turboBit.toByte(),                                // EN: sleep/turbo (0x02)/Fahrenheit (we use Celsius) / DE: Sleep/Turbo (0x02)/Fahrenheit (wir nutzen Celsius)
            0x00, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00,
            temperatureAlt.toByte(),                          // EN: alt temperature (extended range) / DE: alt. Temperatur (erweiterter Bereich)
            humidity.toByte(),                                // EN: target humidity / DE: Soll-Luftfeuchte
            0x00,
            0x00,                                             // EN: freeze protection / DE: Frostschutz
            0x00,                                             // EN: independent aux heat / DE: unabhängige Zusatzheizung
            0x00,
        )
        return frame(FRAME_CONTROL, data)
    }

    /**
     * EN: Build a SetProperties control frame (port of SetPropertiesCommand).
     *     Payload: 0xB0, count, then per property: propId (LE16), valueLen=1, value.
     * DE: Einen SetProperties-Steuer-Frame bauen (Portierung von SetPropertiesCommand).
     *     Nutzlast: 0xB0, Anzahl, dann je Eigenschaft: propId (LE16), valueLen=1, Wert.
     */
    fun buildSetProperties(props: List<Pair<Int, Int>>): ByteArray {
        val out = ArrayList<Byte>()
        out.add(0xB0.toByte()); out.add(props.size.toByte())
        for ((id, v) in props) {
            out.add((id and 0xFF).toByte()); out.add(((id shr 8) and 0xFF).toByte())
            out.add(0x01); out.add((v and 0xFF).toByte())
        }
        return frame(FRAME_CONTROL, out.toByteArray())
    }

    fun buildSetProperty(propId: Int, value: Int): ByteArray = buildSetProperties(listOf(propId to value))

    /**
     * EN: Build a GetProperties query (port of GetPropertiesCommand, 0xB1) that asks the device for the
     *     CURRENT value of specific properties. Payload: 0xB1, count, then each propId as LE16. Needed to
     *     read back capability-gated states (e.g. outdoor-silent) that are NOT in the basic StateResponse.
     * DE: Eine GetProperties-Abfrage bauen (Portierung von GetPropertiesCommand, 0xB1), die das Gerät nach
     *     dem AKTUELLEN Wert bestimmter Eigenschaften fragt. Nutzlast: 0xB1, Anzahl, dann je propId als
     *     LE16. Nötig, um kapazitätsabhängige Zustände (z. B. Außengerät-Leise) zurückzulesen, die NICHT
     *     im Basis-StateResponse stehen.
     */
    fun buildGetProperties(props: List<Int>): ByteArray {
        val out = ArrayList<Byte>()
        out.add(0xB1.toByte()); out.add(props.size.toByte())
        for (id in props) {
            out.add((id and 0xFF).toByte()); out.add(((id shr 8) and 0xFF).toByte())
        }
        return frame(FRAME_QUERY, out.toByteArray())
    }

    /**
     * EN: Parse a PropertiesResponse (0xB1) into a map of propId → first value byte, or null if not a
     *     properties frame. Layout after the 0xB1/count header: per property [id LE16][result][size][value…].
     *     Mirrors msmart's PropertiesResponse._parse (skips zero-size entries; result bit 0x10 = error).
     * DE: Eine PropertiesResponse (0xB1) in eine Map propId → erstes Wert-Byte parsen, sonst null.
     *     Aufbau nach dem 0xB1/Anzahl-Kopf: je Eigenschaft [id LE16][Ergebnis][Größe][Wert…]. Entspricht
     *     msmarts PropertiesResponse._parse (leere Einträge überspringen; Ergebnis-Bit 0x10 = Fehler).
     */
    fun parseProperties(frame: ByteArray): Map<Int, Int>? {
        if (frame.size < 12) return null
        val p = frame.copyOfRange(10, frame.size - 2)
        if (p.size < 2 || (p[0].toInt() and 0xFF) != 0xB1) return null
        val count = p[1].toInt() and 0xFF
        val result = HashMap<Int, Int>()
        var i = 2
        var n = 0
        while (n < count && i + 4 <= p.size) {
            val id = (p[i].toInt() and 0xFF) or ((p[i + 1].toInt() and 0xFF) shl 8)
            // p[i+2] = result (bit 0x10 = error), p[i+3] = size
            val size = p[i + 3].toInt() and 0xFF
            if (size == 0) { i += 4; n++; continue }
            if (i + 4 + size > p.size) break
            val error = (p[i + 2].toInt() and 0x10) != 0
            if (!error) result[id] = p[i + 4].toInt() and 0xFF
            i += 4 + size; n++
        }
        return result
    }

    /**
     * EN: Build a query for the basic state (port of GetStateCommand).
     * DE: Eine Abfrage des Basiszustands bauen (Portierung von GetStateCommand).
     */
    fun buildGetState(): ByteArray {
        val data = byteArrayOf(
            0x41, 0x81.toByte(), 0x00, 0xFF.toByte(), 0x03, 0xFF.toByte(), 0x00,
            0x02,                                   // temperature type: indoor
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0x03,
        )
        return frame(FRAME_QUERY, data)
    }

    /**
     * EN: Build a "toggle display" command (port of msmart ToggleDisplayCommand). It is structured like
     *     GetState but with the display-request marker (byte 1 = 0x61), and it *flips* the indoor unit's
     *     LED panel on/off — there is no separate on/off, only a toggle, and the state isn't reliably
     *     readable. Sent as a QUERY frame.
     * DE: Einen „Display umschalten"-Befehl bauen (Portierung von msmart ToggleDisplayCommand). Aufgebaut
     *     wie GetState, aber mit der Display-Anforderungs-Markierung (Byte 1 = 0x61); er *kippt* die
     *     LED-Anzeige des Innengeräts ein/aus — es gibt kein separates Ein/Aus, nur ein Umschalten, und der
     *     Zustand ist nicht zuverlässig auslesbar. Wird als QUERY-Frame gesendet.
     */
    fun buildToggleDisplay(): ByteArray {
        val data = byteArrayOf(
            0x41, 0x61, 0x00, 0xFF.toByte(), 0x02, 0x00, 0x02,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x03,
        )
        return frame(FRAME_QUERY, data)
    }

    private fun parseTemp(data: Int, decimals: Double, fahrenheit: Boolean): Double? {
        if (data == 0xFF) return null
        val t = (data - 50) / 2.0
        if (!fahrenheit && decimals > 0) return t.toInt() + (if (t >= 0) decimals else -decimals)
        if (decimals >= 0.5) return t.toInt() + (if (t >= 0) 0.5 else -0.5)
        return t
    }

    /**
     * EN: Parse a StateResponse frame (port of StateResponse._parse). Returns null if not a state frame.
     * DE: Einen StateResponse-Frame parsen (Portierung von StateResponse._parse). Null, wenn es kein Zustands-Frame ist.
     */
    fun parseState(frame: ByteArray): AcState? {
        if (frame.size < 12) return null
        val p = frame.copyOfRange(10, frame.size - 2)   // strip 10-byte header + 2 trailing bytes
        if (p.size < 17) return null
        if ((p[0].toInt() and 0xFF) != 0xC0) return null   // only parse real StateResponse (0xC0)
        fun b(i: Int) = p[i].toInt() and 0xFF
        val powerOn = (b(1) and 0x1) != 0
        val fahrenheit = (b(10) and 0x4) != 0
        var targetTemp = (b(2) and 0xF) + 16.0 + (if (b(2) and 0x10 != 0) 0.5 else 0.0)
        val altT = b(13) and 0x1F
        if (altT != 0) targetTemp = altT + 12.0 + (if (b(2) and 0x10 != 0) 0.5 else 0.0)
        val mode = (b(2) shr 5) and 0x7
        val fan = b(3) and 0x7F
        val indoor = parseTemp(b(11), (b(15) and 0xF) / 10.0, fahrenheit)
        val outdoor = parseTemp(b(12), (b(15) shr 4) / 10.0, fahrenheit)
        // EN: Option states are reported in the same frame — read them so the UI toggles reflect reality
        //     (swing byte 7, eco/purifier byte 9, display byte 14, filter alert byte 13). Indices match msmart.
        // DE: Die Optionszustände stehen im selben Frame — auslesen, damit die UI-Schalter die Realität
        //     zeigen (Swing Byte 7, Eco/Purifier Byte 9, Display Byte 14, Filter-Alarm Byte 13). Indizes wie msmart.
        val swingOn = (b(7) and 0xF) != 0
        val ecoOn = (b(9) and 0x10) != 0
        val anionOn = (b(9) and 0x20) != 0
        val displayOn = b(14) != 0x70
        val filterAlert = (b(13) and 0x20) != 0
        // EN: Turbo is reported in two spots (msmart StateResponse: byte 8 bit 5 OR byte 10 bit 1) —
        //     different firmwares use different ones, so OR them. DE: Turbo wird an zwei Stellen gemeldet
        //     (msmart StateResponse: Byte 8 Bit 5 ODER Byte 10 Bit 1) — je nach Firmware unterschiedlich,
        //     daher per ODER zusammenführen.
        val turboOn = (b(8) and 0x20) != 0 || (b(10) and 0x2) != 0
        return AcState(powerOn, mode, targetTemp, fan, indoor, outdoor, b(16), swingOn, ecoOn, anionOn, displayOn, filterAlert, turboOn)
    }

    /**
     * EN: Query energy usage / real-time power (port of GetEnergyUsageCommand).
     * DE: Energieverbrauch / Echtzeit-Leistung abfragen (Portierung von GetEnergyUsageCommand).
     */
    fun buildGetEnergyUsage(): ByteArray {
        val data = ByteArray(20)
        data[0] = 0x41; data[1] = 0x21; data[2] = 0x01; data[3] = 0x44
        return frame(FRAME_QUERY, data)
    }

    /**
     * EN: Generic group-data query (port of midea-msmart PR #278 GetGroupCommand). Same request shape
     *     as the energy query, but byte[3] selects the group: 0x40 | group. Groups we use: 1 = outdoor
     *     unit performance, 2 = indoor fan/pump, 5 = humidity/defrost, 7 = outdoor unit power.
     *     (Group 4 = energy is still sent via buildGetEnergyUsage.)
     * DE: Generische Gruppendaten-Abfrage (Portierung von midea-msmart PR #278 GetGroupCommand). Gleiche
     *     Anfrage-Form wie die Energie-Abfrage, aber Byte[3] wählt die Gruppe: 0x40 | group. Genutzte
     *     Gruppen: 1 = Außengerät-Leistung, 2 = Innenlüfter/Pumpe, 5 = Feuchte/Abtauen, 7 = Außengerät-Leistung (W).
     *     (Gruppe 4 = Energie geht weiterhin über buildGetEnergyUsage.)
     */
    fun buildGetGroup(group: Int): ByteArray {
        val data = ByteArray(20)
        data[0] = 0x41; data[1] = 0x21; data[2] = 0x01; data[3] = (0x40 or (group and 0xF)).toByte()
        return frame(FRAME_QUERY, data)
    }

    /**
     * EN: Parse energy usage from an EnergyUsageResponse (group-data 4), or null.
     * DE: Energieverbrauch aus einer EnergyUsageResponse (Gruppendaten 4) parsen, sonst null.
     */
    fun parseEnergyUsage(frame: ByteArray): EnergyUsage? {
        if (frame.size < 12) return null
        val p = frame.copyOfRange(10, frame.size - 2)
        if (p.size < 19) return null
        if ((p[0].toInt() and 0xFF) != 0xC1) return null      // group-data response
        if ((p[3].toInt() and 0xF) != 4) return null          // energy group
        fun bcd(d: Int) = 10 * ((d shr 4) and 0xF) + (d and 0xF)
        fun energy(o: Int) = 10000.0 * bcd(p[o].toInt() and 0xFF) + 100.0 * bcd(p[o + 1].toInt() and 0xFF) +
            bcd(p[o + 2].toInt() and 0xFF) + 0.01 * bcd(p[o + 3].toInt() and 0xFF)
        // EN: Power is binary-encoded (÷10), NOT BCD — BCD under-reports ~3.4× (validated vs a Shelly plug).
        // DE: Die Leistung ist binär kodiert (÷10), NICHT BCD — BCD meldet ~3,4× zu wenig (gegen eine Shelly-Steckdose verifiziert).
        val d16 = p[16].toInt() and 0xFF; val d17 = p[17].toInt() and 0xFF; val d18 = p[18].toInt() and 0xFF
        val power = ((d16 shl 16) or (d17 shl 8) or d18) / 10.0
        val total = energy(4)
        val current = energy(12)
        // EN: Treat all-zero as "no energy monitoring". / DE: Komplett null = „keine Energiemessung".
        if (power == 0.0 && total == 0.0 && current == 0.0) return EnergyUsage(Double.NaN, Double.NaN, Double.NaN)
        return EnergyUsage(power, total, current)
    }

    /**
     * EN: Strip the 10-byte header + 2 trailing bytes and verify this is a group-data response (0xC1)
     *     for the requested [group]. Returns the inner payload (payload[0] = 0xC1, payload[3] = group
     *     byte) or null. Shared by all Group1/2/7 parsers.
     * DE: Den 10-Byte-Kopf + 2 Endbytes entfernen und prüfen, dass dies ein Gruppendaten-Response (0xC1)
     *     für die angeforderte [group] ist. Liefert die innere Nutzlast (payload[0] = 0xC1,
     *     payload[3] = Gruppen-Byte) oder null. Von allen Group1/2/7-Parsern genutzt.
     */
    private fun groupPayload(frame: ByteArray, group: Int, minSize: Int): ByteArray? {
        if (frame.size < 12) return null
        val p = frame.copyOfRange(10, frame.size - 2)
        if (p.size < minSize) return null
        if ((p[0].toInt() and 0xFF) != 0xC1) return null      // group-data response
        if ((p[3].toInt() and 0xF) != group) return null      // requested group
        return p
    }

    /**
     * EN: Parse Group 1 — outdoor-unit performance (port of PR #278 Group1Response): compressor
     *     frequency/current/voltage and the refrigerant-circuit temperatures T1–T4 + discharge pipe TP.
     * DE: Gruppe 1 parsen — Außengerät-Leistung (Portierung von PR #278 Group1Response):
     *     Kompressor-Frequenz/-Strom/-Spannung und die Kältekreis-Temperaturen T1–T4 + Druckrohr TP.
     */
    fun parseGroup1(frame: ByteArray): Group1Data? {
        val p = groupPayload(frame, 1, 15) ?: return null
        fun b(i: Int) = p[i].toInt() and 0xFF
        return Group1Data(
            compressorFrequency = b(4),
            targetCompressorFrequency = b(5),
            compressorCurrent = b(7),
            compressorVoltage = b(8),
            // EN: T1/T2 use offset 30: (raw - 30) / 2. DE: T1/T2 nutzen Offset 30: (raw - 30) / 2.
            tempIndoorCoil = (b(10) - 30) / 2.0,
            tempEvaporator = (b(11) - 30) / 2.0,
            // EN: T3/T4 use offset 50: (raw - 50) / 2. DE: T3/T4 nutzen Offset 50: (raw - 50) / 2.
            tempCondenser = (b(12) - 50) / 2.0,
            tempOutdoor = (b(13) - 50) / 2.0,
            // EN: TP raw byte is a direct °C reading. DE: TP-Rohbyte ist ein direkter °C-Wert.
            tempDischargePipe = b(14),
        )
    }

    /**
     * EN: Parse Group 2 — indoor-unit fan data (port of PR #278 Group2Response): actual/target indoor
     *     fan speed (raw × 8, RPM-equivalent) and the condensate water-pump state (byte 8, bit 4).
     * DE: Gruppe 2 parsen — Innengerät-Lüfterdaten (Portierung von PR #278 Group2Response): Ist-/Soll-
     *     Innenlüfterdrehzahl (roh × 8, RPM-äquivalent) und der Kondensat-Pumpen-Zustand (Byte 8, Bit 4).
     */
    fun parseGroup2(frame: ByteArray): Group2Data? {
        val p = groupPayload(frame, 2, 9) ?: return null
        fun b(i: Int) = p[i].toInt() and 0xFF
        return Group2Data(
            targetIndoorFanSpeed = b(4) * 8,
            indoorFanSpeed = b(5) * 8,
            // EN: Bit 4 of byte 8 = condensate pump running (or float-switch "tank full"). DE: Bit 4 von Byte 8 = Kondensatpumpe läuft (oder Schwimmerschalter „Tank voll").
            waterPumpRunning = (b(8) and 0x10) != 0,
        )
    }

    /**
     * EN: Parse Group 7 — outdoor-unit real-time power in Watts (port of PR #278 Group7Response):
     *     two-byte little-endian value at bytes 10/11.
     * DE: Gruppe 7 parsen — Echtzeit-Leistung des Außengeräts in Watt (Portierung von PR #278
     *     Group7Response): Zwei-Byte-Little-Endian-Wert an Byte 10/11.
     */
    fun parseGroup7(frame: ByteArray): Group7Data? {
        val p = groupPayload(frame, 7, 12) ?: return null
        fun b(i: Int) = p[i].toInt() and 0xFF
        return Group7Data(compressorPower = (b(10) + 256 * b(11)).toDouble())
    }

    /**
     * EN: Query capabilities (port of GetCapabilitiesCommand, B5). The B5 capabilities can span two
     *     pages; [additional] = true requests the second page.
     * DE: Fähigkeiten abfragen (Portierung von GetCapabilitiesCommand, B5). Die B5-Fähigkeiten können
     *     sich über zwei Seiten erstrecken; [additional] = true fordert die zweite Seite an.
     */
    fun buildGetCapabilities(additional: Boolean = false): ByteArray =
        frame(FRAME_QUERY, byteArrayOf(0xB5.toByte(), 0x01, if (additional) 0x01 else 0x00))

    /**
     * EN: Parse a CapabilitiesResponse (0xB5) into the feature flags we care about: compressor
     *     rate-select (gear: 0/2/5), ionizer (anion), self-clean and outdoor-silent. Each capability
     *     is a 2-byte id + 1-byte size + value bytes; support is read from the first value byte.
     * DE: Eine CapabilitiesResponse (0xB5) in die für uns relevanten Funktions-Flags parsen:
     *     Kompressor-Drossel (Gang: 0/2/5), Ionisierer (Anion), Selbstreinigung und Außengerät-Leise.
     *     Jede Fähigkeit ist 2-Byte-ID + 1-Byte-Größe + Wert-Bytes; die Unterstützung steht im ersten Wert-Byte.
     */
    fun parseCapabilities(frame: ByteArray): AcCapabilities? {
        if (frame.size < 13) return null
        val p = frame.copyOfRange(10, frame.size - 2)
        if (p.size < 3 || (p[0].toInt() and 0xFF) != 0xB5) return null
        val count = p[1].toInt() and 0xFF
        var i = 2
        var n = 0
        var rateLevels = 0
        var anion = false
        var selfClean = false
        var outSilent = false
        while (n < count && i + 3 <= p.size) {
            val id = (p[i].toInt() and 0xFF) or ((p[i + 1].toInt() and 0xFF) shl 8)
            val size = p[i + 2].toInt() and 0xFF
            if (size == 0) { i += 3; n++; continue }
            if (i + 3 + size > p.size) break
            val value = p[i + 3].toInt() and 0xFF
            when (id) {
                PROP_RATE_SELECT -> rateLevels = when { value == 1 -> 2; value >= 2 -> 5; else -> 0 }
                PROP_ANION -> if (value == 1) anion = true
                PROP_SELF_CLEAN -> if (value == 1) selfClean = true
                PROP_OUT_SILENT -> if (value == 1 || value == 3) outSilent = true
            }
            i += 3 + size; n++
        }
        return AcCapabilities(rateLevels, anion, selfClean, outSilent)
    }
}

/**
 * EN: AC energy usage (W and kWh). NaN = unavailable / device has no energy monitoring.
 * DE: Energieverbrauch der Klima (W und kWh). NaN = nicht verfügbar / Gerät hat keine Energiemessung.
 */
data class EnergyUsage(val powerW: Double, val totalKwh: Double, val currentKwh: Double)

/**
 * EN: Group 1 diagnostics — outdoor-unit performance: compressor frequency (Hz), current (A), voltage
 *     (V) and the refrigerant-circuit temperatures (°C). Naming follows PR #278 (compressor_* rather
 *     than outdoor_unit_* — on the PortaSplit the compressor sits in the indoor unit). Beta feature.
 * DE: Gruppe-1-Diagnose — Außengerät-Leistung: Kompressor-Frequenz (Hz), -Strom (A), -Spannung (V) und
 *     die Kältekreis-Temperaturen (°C). Benennung wie PR #278 (compressor_* statt outdoor_unit_* — bei
 *     der PortaSplit sitzt der Kompressor im Innengerät). Beta-Funktion.
 */
data class Group1Data(
    val compressorFrequency: Int?,
    val targetCompressorFrequency: Int?,
    val compressorCurrent: Int?,
    val compressorVoltage: Int?,
    val tempIndoorCoil: Double?,     // EN: T1 / DE: T1
    val tempEvaporator: Double?,     // EN: T2 / DE: T2
    val tempCondenser: Double?,      // EN: T3 / DE: T3
    val tempOutdoor: Double?,        // EN: T4 / DE: T4
    val tempDischargePipe: Int?,     // EN: TP / DE: TP
)

/**
 * EN: Group 2 diagnostics — indoor-unit fan speed (RPM-equivalent) + condensate water-pump state. Beta.
 * DE: Gruppe-2-Diagnose — Innenlüfterdrehzahl (RPM-äquivalent) + Kondensat-Pumpen-Zustand. Beta.
 */
data class Group2Data(
    val targetIndoorFanSpeed: Int?,
    val indoorFanSpeed: Int?,
    val waterPumpRunning: Boolean?,
)

/**
 * EN: Group 7 diagnostics — outdoor-unit real-time power draw in Watts. Beta.
 * DE: Gruppe-7-Diagnose — Echtzeit-Leistungsaufnahme des Außengeräts in Watt. Beta.
 */
data class Group7Data(val compressorPower: Double?)

/**
 * EN: Live device state read back from the AC (the snapshot driving the UI readouts).
 * DE: Live-Gerätezustand, von der Klima zurückgelesen (die Momentaufnahme für die UI-Anzeigen).
 */
data class AcState(
    val powerOn: Boolean,
    val mode: Int,
    val targetTemp: Double,
    val fanSpeed: Int,
    val indoorTemp: Double?,
    val outdoorTemp: Double?,
    val errorCode: Int,
    // EN: Device-reported option states (read back so the UI toggles match the unit / physical remote).
    // DE: Vom Gerät gemeldete Optionszustände (zurückgelesen, damit die UI-Schalter zum Gerät / zur Fernbedienung passen).
    val swingOn: Boolean = false,
    val eco: Boolean = false,
    val anion: Boolean = false,
    val displayOn: Boolean = true,
    val filterAlert: Boolean = false,
    val turbo: Boolean = false,
)

/**
 * EN: Optional, device-specific capabilities read from the B5 response. Drives which extra toggles
 *     the UI shows (we never offer a feature the unit didn't report).
 * DE: Optionale, gerätespezifische Fähigkeiten aus dem B5-Response. Bestimmt, welche zusätzlichen
 *     Schalter die UI zeigt (wir bieten nie eine Funktion an, die das Gerät nicht gemeldet hat).
 */
data class AcCapabilities(
    val rateLevels: Int = 0,
    val anion: Boolean = false,
    val selfClean: Boolean = false,
    val outSilent: Boolean = false,
)

/**
 * EN: No cloud would hand out a token for the unit; the unit itself never got to answer. The fix is a
 *     different token source: the user's own Midea account or a token from Home Assistant/msmart.
 * DE: Keine Cloud hat ein Token für die Anlage herausgegeben; die Anlage selbst kam nie zu Wort.
 *     Abhilfe ist eine andere Token-Quelle: das eigene Midea-Konto oder ein Token aus Home Assistant/msmart.
 */
class MideaTokenUnavailableError(msg: String) : Exception(msg)

/** EN: Connection state for the UI. / DE: Verbindungszustand für die UI. */
enum class MideaConnState { Idle, Discovering, Connecting, Connected, Error }

/**
 * EN: One AC session: discover → cloud token → authenticate → control. Holds the last state we set
 *     for the controlled device, so each command we build is internally coherent.
 * DE: Eine AC-Sitzung: Finden → Cloud-Token → Authentifizieren → Steuern. Hält den zuletzt
 *     gesetzten Zustand des gesteuerten Geräts, damit jeder gebaute Befehl in sich stimmig ist.
 */
class MideaAcSession(
    val device: MideaDevice,
    region: String = "DE",
    // EN: Previously persisted (token, key) for this device. When present, connect() tries it first
    //     and authenticates fully offline — no cloud, no internet.
    // DE: Zuvor gespeichertes (Token, Key) für dieses Gerät. Falls vorhanden, probiert connect() es
    //     zuerst und authentifiziert vollständig offline — ohne Cloud, ohne Internet.
    private val cachedCreds: Pair<String, String>? = null,
    // EN: Invoked with a freshly fetched (token, key) so the caller can persist it for next time.
    // DE: Wird mit einem frisch geholten (Token, Key) aufgerufen, damit der Aufrufer es für das nächste Mal speichern kann.
    private val onCredsFetched: ((token: String, key: String) -> Unit)? = null,
) {
    private val cloud = MideaCloud(region)
    private val lan = MideaLan(device.ip, device.port, device.id)
    private var token: String? = null
    private var key: String? = null

    // EN: Last-known set state — we drive state explicitly rather than echoing device reports.
    // DE: Zuletzt gesetzter Zustand — wir steuern den Zustand aktiv, statt Gerätemeldungen zu spiegeln.
    var powerOn = true
    var mode = MideaAc.MODE_COOL
    var tempC = 24.0
    var fan = 60
    var swing = 0
    var eco = false
    var anion = false   // EN: ionizer/purifier — carried in every SetState so it isn't cleared / DE: Ionisierer/Purifier — in jedem SetState mitgeführt, damit er nicht gelöscht wird
    var turbo = false   // EN: turbo/boost — carried in every SetState like the ionizer (issue #13) / DE: Turbo/Boost — wie der Ionisierer in jedem SetState mitgeführt (Issue #13)
    var beep = false   // EN: when true, the unit chirps on every command / DE: wenn true, piept das Gerät bei jedem Befehl

    val authenticated: Boolean get() = lan.authenticated

    /**
     * EN: Fetch token/key from the cloud (trying both udpid byte orders) and authenticate the LAN session.
     * DE: Token/Schlüssel aus der Cloud holen (beide udpid-Byte-Reihenfolgen versuchen) und die LAN-Sitzung authentifizieren.
     */
    suspend fun connect() {
        if (device.version != 3) {
            // EN: V2 devices need no token/key — not implemented here (most modern units are V3).
            // DE: V2-Geräte brauchen kein Token/Schlüssel — hier nicht umgesetzt (die meisten neuen Geräte sind V3).
            throw MideaProtocolError("Nur V3-Geräte werden unterstützt (Gerät meldet V${device.version}).")
        }
        // EN: Fast offline path — reuse a previously persisted token/key, so no internet is needed.
        //     If it fails (stale token or device unreachable), fall through to the cloud path below.
        // DE: Schneller Offline-Pfad — zuvor gespeichertes Token/Schlüssel wiederverwenden, sodass kein
        //     Internet nötig ist. Schlägt es fehl (veraltetes Token oder Gerät nicht erreichbar), unten
        //     auf den Cloud-Pfad zurückfallen.
        cachedCreds?.let { (t, k) ->
            try {
                lan.connectAndAuthenticate(t, k)
                token = t; key = k
                return
            } catch (e: java.io.IOException) {
                // EN: Unreachable or busy unit. A fresh token cannot fix that, and asking the cloud would
                //     turn a network hiccup into a false "no token, sign in with your Midea account".
                // DE: Anlage nicht erreichbar oder belegt. Ein neues Token hilft da nicht, und die Cloud zu
                //     fragen machte aus einem Netzaussetzer ein falsches „kein Token, mit Midea-Konto anmelden".
                throw e
            } catch (_: Exception) {
                // EN: The unit refused or garbled the handshake: the token is stale, fetch a fresh one.
                // DE: Die Anlage hat den Handshake abgelehnt oder verstümmelt: Token veraltet, frisch holen.
            }
        }
        var lastError: Exception? = null
        var cloudOnly = true   // EN: every failure came from the cloud, the unit never answered / DE: jeder Fehler kam aus der Cloud, die Anlage kam nie zu Wort
        for (udpid in udpidCandidates()) {
            try {
                val (t, k) = cloud.getToken(udpid)
                lan.connectAndAuthenticate(t, k)
                token = t; key = k   // EN: keep in-memory for transparent reconnects / DE: für transparente Reconnects im Speicher behalten
                onCredsFetched?.invoke(t, k)   // EN: let the caller persist it for offline reuse / DE: dem Aufrufer das Speichern für die Offline-Nutzung ermöglichen
                return
            } catch (e: Exception) {
                lastError = e
                if (e !is MideaCloudError) cloudOnly = false
            }
        }
        // EN: NetHome Plus answers getToken with "9999 system error" for everyone since late August 2026
        //     (msmart issue #290). That is no verdict of the unit, so say so: the app then offers the
        //     user's own Midea account or a manual token instead of a dead end.
        // DE: NetHome Plus beantwortet getToken seit Ende August 2026 für alle mit „9999 system error"
        //     (msmart Issue #290). Das ist kein Urteil der Anlage; die App bietet dann das eigene
        //     Midea-Konto oder einen manuellen Token an statt einer Sackgasse.
        if (cloudOnly && lastError != null) throw MideaTokenUnavailableError(lastError.message ?: "")
        throw lastError ?: MideaProtocolError("Authentifizierung fehlgeschlagen")
    }

    /**
     * EN: Connect with a token fetched through the user's OWN Midea account (SmartHome cloud, the
     *     backend of the MSmartHome app). The token is only handed to [onCredsFetched] (persisted)
     *     after the unit accepted the handshake, because the cloud also returns a plausible pair for
     *     the wrong udpid byte order (msmart issue #291).
     *     Throws [MideaCloudAccountError] (wrong login / unit not in account), IOException (no internet
     *     or unit unreachable) or [MideaProtocolError] (unit rejected the token).
     * DE: Mit einem Token verbinden, das über das EIGENE Midea-Konto des Nutzers geholt wird. Das Token
     *     geht erst an [onCredsFetched] (wird gespeichert), wenn die Anlage den Handshake angenommen
     *     hat, weil die Cloud auch für die falsche udpid-Bytefolge ein plausibles Paar liefert.
     */
    suspend fun connectWithAccount(account: String, password: String) {
        if (device.version != 3) {
            throw MideaProtocolError("Nur V3-Geräte werden unterstützt (Gerät meldet V${device.version}).")
        }
        val accountCloud = MideaSmartHomeCloud(account, password)
        var lastError: Exception? = null
        for (udpid in udpidCandidates()) {
            val (t, k) = try {
                accountCloud.getToken(udpid, device.id)
            } catch (e: MideaCloudAccountError) {
                if (e.isWrongLogin || e.isNotInAccount) throw e   // EN: same for both byte orders / DE: gilt für beide Bytefolgen
                lastError = e; continue
            }
            try {
                lan.connectAndAuthenticate(t, k)
                token = t; key = k
                onCredsFetched?.invoke(t, k)
                return
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: MideaProtocolError("Authentifizierung fehlgeschlagen")
    }

    /**
     * EN: The udpid for both byte orders of the device id; units differ, so both are tried.
     * DE: Die udpid für beide Bytefolgen der Geräte-ID; Geräte unterscheiden sich, also werden beide probiert.
     */
    private fun udpidCandidates(): List<String> = listOf(true, false).map { little ->
        val idBytes = ByteArray(6) {
            if (little) ((device.id shr (8 * it)) and 0xFF).toByte()
            else ((device.id shr (8 * (5 - it))) and 0xFF).toByte()
        }
        MideaCrypto.udpid(idBytes).joinToString("") { "%02x".format(it) }
    }

    /**
     * EN: Re-open the socket and re-authenticate with the cached token/key (cheap, ~0.5 s).
     * DE: Socket neu öffnen und mit zwischengespeichertem Token/Schlüssel neu authentifizieren (günstig, ~0,5 s).
     */
    private suspend fun reauth() {
        val t = token; val k = key
        if (t == null || k == null) throw MideaProtocolError("Keine Sitzungsdaten – erst verbinden.")
        lan.connectAndAuthenticate(t, k)
    }

    /**
     * EN: Send a command, transparently reconnecting once if the (often idle-timed-out) V3 socket was
     *     closed by the device — mirrors msmart's auto-reconnect in send().
     * DE: Einen Befehl senden und einmal transparent neu verbinden, falls das (oft per Leerlauf-Timeout)
     *     vom Gerät geschlossene V3-Socket weg ist — entspricht dem Auto-Reconnect in msmarts send().
     */
    private suspend fun send(frame: ByteArray) {
        try {
            lan.sendCommand(frame)
        } catch (e: Exception) {
            reauth()
            lan.sendCommand(frame)
        }
    }

    /**
     * EN: Push the full current state to the device in one SetState frame.
     * DE: Den kompletten aktuellen Zustand in einem SetState-Frame an das Gerät senden.
     */
    suspend fun apply() {
        send(MideaAc.buildSetState(powerOn, mode, tempC, fan, swing, beep = beep, eco = eco, anion = anion, turbo = turbo))
    }

    // EN: Convenience setters — update one field, then re-send the whole state.
    // DE: Komfort-Setter — ein Feld ändern, dann den gesamten Zustand erneut senden.
    suspend fun setPower(on: Boolean) { powerOn = on; apply() }
    suspend fun setMode(m: Int) { mode = m; apply() }
    suspend fun setTemp(temp: Double) { tempC = temp.coerceIn(16.0, 30.0); apply() }
    suspend fun setCool(temp: Double) { mode = MideaAc.MODE_COOL; tempC = temp; apply() }
    // EN: 1–100 = explicit speed, 102 = auto. Must NOT clamp to 100 or "Auto" collapses to full speed.
    // DE: 1–100 = feste Stufe, 102 = Auto. Darf NICHT auf 100 begrenzt werden, sonst wird „Auto" zu Volllast.
    suspend fun setFan(level: Int) { fan = level.coerceIn(1, 102); apply() }
    suspend fun setSwing(on: Boolean) { swing = if (on) 0x3F else 0; apply() }
    suspend fun setEco(on: Boolean) { eco = on; apply() }
    /**
     * EN: Turbo/boost on/off — full-power cooling/heating until switched off (issue #13). Sent via the
     *     two SetState turbo bits like msmart; the device confirms it in the state frame, so the toggle
     *     reflects reality after the next poll.
     * DE: Turbo/Boost ein/aus — Volllast-Kühlen/-Heizen bis zum Ausschalten (Issue #13). Über die beiden
     *     SetState-Turbo-Bits gesendet wie msmart; das Gerät bestätigt ihn im State-Frame, der Schalter
     *     zeigt nach dem nächsten Poll also die Realität.
     */
    suspend fun setTurbo(on: Boolean) { turbo = on; apply() }

    /**
     * EN: Compressor throttle: 100 = off/full, 75, 50. Buzzer is kept off in the same command.
     * DE: Kompressor-Drossel: 100 = aus/voll, 75, 50. Der Signalton bleibt im selben Befehl aus.
     */
    suspend fun setRate(rate: Int) {
        send(MideaAc.buildSetProperties(listOf(MideaAc.PROP_RATE_SELECT to rate, MideaAc.PROP_BUZZER to 0)))
    }

    /**
     * EN: Globally enable/disable the prompt tone (buzzer).
     * DE: Den Quittungston (Signalton) global ein-/ausschalten.
     */
    suspend fun setBuzzer(on: Boolean) {
        send(MideaAc.buildSetProperties(listOf(MideaAc.PROP_BUZZER to if (on) 1 else 0)))
    }

    /**
     * EN: Ionizer / air purifier on/off (only on units that report it). Sent via SetState (the purifier
     *     bit) like msmart — this both sets it and keeps it carried in every later SetState, so changing
     *     temp/mode no longer turns it off.
     * DE: Ionisierer / Luftreiniger ein/aus (nur bei Geräten, die ihn melden). Wird über SetState (das
     *     Purifier-Bit) gesendet wie msmart — das setzt ihn und führt ihn in jedem späteren SetState mit,
     *     sodass Temp-/Modus-Änderungen ihn nicht mehr ausschalten.
     */
    suspend fun setAnion(on: Boolean) { anion = on; apply() }

    /** EN: Start/stop the self-clean cycle. DE: Den Selbstreinigungs-Zyklus starten/stoppen. */
    suspend fun setSelfClean(on: Boolean) {
        send(MideaAc.buildSetProperties(listOf(MideaAc.PROP_SELF_CLEAN to if (on) 1 else 0, MideaAc.PROP_BUZZER to 0)))
    }

    /**
     * EN: Outdoor-unit silent mode on/off. The device expects value 3 for "on" and 0 for "off" (like
     *     msmart-ng); value 1 is silently discarded by the unit.
     *
     *     IMPORTANT (verified on a PortaSplit with the Group-1 compressor-frequency readout, 2026-07-20):
     *     turning silent mode ON caps the compressor target frequency (e.g. 78 → 29 Hz), but sending the
     *     OFF property (value 0) does NOT release that cap — the compressor stays throttled until the unit
     *     re-evaluates on a SetState frame. So on OFF we additionally re-assert the full state (apply),
     *     which lets the compressor ramp back to normal immediately. On ON we do NOT send SetState, or it
     *     would re-evaluate and undo the cap we just requested.
     * DE: Leise-Modus des Außengeräts ein/aus. Das Gerät erwartet Wert 3 für „an" und 0 für „aus" (wie
     *     msmart-ng); Wert 1 wird vom Gerät stumm verworfen.
     *
     *     WICHTIG (an einer PortaSplit mit der Group-1-Kompressorfrequenz verifiziert, 2026-07-20):
     *     Leise-Modus AN begrenzt die Soll-Kompressorfrequenz (z. B. 78 → 29 Hz), aber das OFF-Property
     *     (Wert 0) hebt die Begrenzung NICHT auf — der Kompressor bleibt gedrosselt, bis das Gerät bei
     *     einem SetState-Frame neu bewertet. Deshalb senden wir bei OFF zusätzlich den vollen Zustand
     *     (apply), damit der Kompressor sofort wieder normal hochfahren kann. Bei ON senden wir KEIN
     *     SetState, sonst würde die gerade gesetzte Begrenzung wieder aufgehoben.
     */
    suspend fun setOutdoorSilent(on: Boolean) {
        send(MideaAc.buildSetProperties(listOf(MideaAc.PROP_OUT_SILENT to if (on) 3 else 0, MideaAc.PROP_BUZZER to 0)))
        if (!on) apply()   // EN: re-assert state so the compressor cap is released / DE: Zustand neu setzen, damit die Kompressor-Begrenzung fällt
    }

    /** EN: Flip the indoor unit's LED display panel on/off (toggle-only; no readable state). DE: Die LED-Anzeige des Innengeräts ein-/ausschalten (nur Umschalten; kein auslesbarer Zustand). */
    suspend fun toggleDisplay() {
        send(MideaAc.buildToggleDisplay())
    }

    /**
     * EN: Read the current device state (power/mode/temps/fan). Null on failure.
     * DE: Den aktuellen Gerätezustand lesen (Ein-Aus/Modus/Temperaturen/Lüfter). Null bei Fehler.
     */
    suspend fun queryState(): AcState? = try {
        MideaAc.parseState(lan.sendCommand(MideaAc.buildGetState()))
    } catch (e: Exception) {
        runCatching { reauth(); MideaAc.parseState(lan.sendCommand(MideaAc.buildGetState())) }.getOrNull()
    }

    /**
     * EN: Read the current outdoor-silent state from the device (issue #6). Returns true/false, or null
     *     if the query failed or the device didn't report it. Unlike swing/eco/etc, out_silent is a
     *     capability-gated property that is NOT in the basic StateResponse, so we read it via GetProperties.
     * DE: Den aktuellen Außengerät-Leise-Zustand vom Gerät lesen (Issue #6). true/false, oder null, wenn
     *     die Abfrage fehlschlug oder das Gerät ihn nicht meldet. Anders als Swing/Eco/… ist out_silent
     *     eine kapazitätsabhängige Eigenschaft, die NICHT im Basis-StateResponse steht — daher GetProperties.
     */
    suspend fun queryOutdoorSilent(): Boolean? {
        val props = try {
            MideaAc.parseProperties(lan.sendCommand(MideaAc.buildGetProperties(listOf(MideaAc.PROP_OUT_SILENT))))
        } catch (e: Exception) {
            runCatching { reauth(); MideaAc.parseProperties(lan.sendCommand(MideaAc.buildGetProperties(listOf(MideaAc.PROP_OUT_SILENT)))) }.getOrNull()
        }
        // EN: msmart decodes out_silent as value == 3 (on). / DE: msmart dekodiert out_silent als Wert == 3 (an).
        return props?.get(MideaAc.PROP_OUT_SILENT)?.let { it == 3 }
    }

    /**
     * EN: Read energy usage (power W + kWh). Best indicator whether the compressor runs.
     * DE: Energieverbrauch lesen (Leistung W + kWh). Bester Indikator, ob der Kompressor läuft.
     */
    suspend fun queryEnergy(): EnergyUsage? = try {
        MideaAc.parseEnergyUsage(lan.sendCommand(MideaAc.buildGetEnergyUsage()))
    } catch (e: Exception) {
        runCatching { reauth(); MideaAc.parseEnergyUsage(lan.sendCommand(MideaAc.buildGetEnergyUsage())) }.getOrNull()
    }

    /**
     * EN: Read Group 1 diagnostics (compressor + refrigerant temps). Beta — not all units answer. Null on failure.
     * DE: Gruppe-1-Diagnose lesen (Kompressor + Kältekreis-Temperaturen). Beta — nicht jedes Gerät antwortet. Null bei Fehler.
     */
    suspend fun queryGroup1(): Group1Data? = try {
        MideaAc.parseGroup1(lan.sendCommand(MideaAc.buildGetGroup(1)))
    } catch (e: Exception) {
        runCatching { reauth(); MideaAc.parseGroup1(lan.sendCommand(MideaAc.buildGetGroup(1))) }.getOrNull()
    }

    /**
     * EN: Read Group 2 diagnostics (indoor fan speed + water pump). Beta. Null on failure.
     * DE: Gruppe-2-Diagnose lesen (Innenlüfterdrehzahl + Wasserpumpe). Beta. Null bei Fehler.
     */
    suspend fun queryGroup2(): Group2Data? = try {
        MideaAc.parseGroup2(lan.sendCommand(MideaAc.buildGetGroup(2)))
    } catch (e: Exception) {
        runCatching { reauth(); MideaAc.parseGroup2(lan.sendCommand(MideaAc.buildGetGroup(2))) }.getOrNull()
    }

    /**
     * EN: Read Group 7 diagnostics (outdoor-unit power in W). Beta. Null on failure.
     * DE: Gruppe-7-Diagnose lesen (Außengerät-Leistung in W). Beta. Null bei Fehler.
     */
    suspend fun queryGroup7(): Group7Data? = try {
        MideaAc.parseGroup7(lan.sendCommand(MideaAc.buildGetGroup(7)))
    } catch (e: Exception) {
        runCatching { reauth(); MideaAc.parseGroup7(lan.sendCommand(MideaAc.buildGetGroup(7))) }.getOrNull()
    }

    /**
     * EN: Read the device's optional capabilities (gear + ionizer/self-clean/outdoor-silent). Queries
     *     both B5 pages and merges them, since some features live on the second page.
     * DE: Die optionalen Fähigkeiten des Geräts lesen (Drossel + Ionisierer/Selbstreinigung/Außen-Leise).
     *     Fragt beide B5-Seiten ab und führt sie zusammen, da manche Funktionen auf der zweiten Seite liegen.
     */
    suspend fun queryCapabilities(): AcCapabilities? {
        val first = try {
            MideaAc.parseCapabilities(lan.sendCommand(MideaAc.buildGetCapabilities(false)))
        } catch (e: Exception) {
            runCatching { reauth(); MideaAc.parseCapabilities(lan.sendCommand(MideaAc.buildGetCapabilities(false))) }.getOrNull()
        }
        // EN: Best-effort second page; older units may not answer. DE: Best-Effort zweite Seite; ältere Geräte antworten evtl. nicht.
        val second = runCatching { MideaAc.parseCapabilities(lan.sendCommand(MideaAc.buildGetCapabilities(true))) }.getOrNull()
        if (first == null && second == null) return null
        return AcCapabilities(
            rateLevels = maxOf(first?.rateLevels ?: 0, second?.rateLevels ?: 0),
            anion = (first?.anion ?: false) || (second?.anion ?: false),
            selfClean = (first?.selfClean ?: false) || (second?.selfClean ?: false),
            outSilent = (first?.outSilent ?: false) || (second?.outSilent ?: false),
        )
    }

    fun close() = lan.close()
}
