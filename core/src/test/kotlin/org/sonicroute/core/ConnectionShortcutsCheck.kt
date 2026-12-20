package org.sonicroute.core

fun main() {
    val a = NotificationPeer("peer-a", "session-a")
    val b = NotificationPeer("peer-b", "session-b")
    val source = PcAudioSource(a.session, a.fingerprint, PcAudioOffer.AVAILABLE)
    val idle = PcListeningState(listOf(source))
    fun plan(peers: List<NotificationPeer> = listOf(a), listening: PcListeningState = idle, pcm: Boolean = true,
        screen: NotificationShare? = null, audio: NotificationShare? = null, consent: Boolean = false) =
        connectionShortcuts(peers, peers.size > 1, listening, pcm, screen, audio, consent)
    fun expect(name: String, value: Boolean) { check(value) { name }; println("PASS $name") }

    expect("offline gives connection management and an explicit stop",
        plan(emptyList()).map { it.action } == listOf(ConnectionAction.OPEN_PC, ConnectionAction.STOP_LAN))
    val first = plan()
    expect("all three directions have one authenticated target and require no target picker", first.map { it.action } ==
        listOf(ConnectionAction.LISTEN, ConnectionAction.PHONE_AUDIO, ConnectionAction.SCREEN) &&
        first.all { it.targets == listOf(a) && !it.choosePeer && !it.runsInService })
    expect("unsupported playback does not offer PC listening", plan(pcm = false).none { it.action == ConnectionAction.LISTEN } &&
        plan(listening = PcListeningState(listOf(source.copy(offer = PcAudioOffer.UNSUPPORTED)))).none { it.action == ConnectionAction.LISTEN })
    expect("multiple connected PCs require a picker even when only one has a listening offer",
        plan(listOf(b, a)).all { it.choosePeer } && plan(listOf(a, b)).first().targets == listOf(a))
    expect("an offer from a previous attachment cannot target a replacement socket",
        plan(listOf(a.copy(session = "new"))).none { it.action == ConnectionAction.LISTEN })

    val tickets = ConnectionActionTickets()
    val original = tickets.publish(first)
    val start = first.first()
    val oldId = original.getValue(start)
    expect("unchanged status keeps its PendingIntent identity", tickets.publish(first) == original)
    expect("forged, background and locked activity launches cannot spend the action",
        tickets.take("guessed", first, false, true) == null && tickets.take(oldId, first, true, true) == null &&
        tickets.take(oldId, first, false, false) == null)
    expect("one unlocked foreground tap can start only its original direction",
        tickets.take(oldId, first, false, true) == start && tickets.take(oldId, first, false, true) == null &&
        tickets.publish(first)[start] != oldId)
    val waiting = plan(listening = idle.copy(selection = PcAudioSelection(source, PcListenPhase.WAITING, "first")))
    val playing = plan(listening = idle.copy(selection = PcAudioSelection(source, PcListenPhase.PLAYING, "first")))
    expect("waiting and playing expose the same exact stop request in the first slot",
        waiting.first() == playing.first() && playing.first() == ConnectionShortcut(ConnectionAction.STOP_LISTEN, listOf(a), "first"))
    val stop = playing.first()
    val stopId = tickets.publish(playing).getValue(stop)
    val restarted = plan(listening = idle.copy(selection = PcAudioSelection(source, PcListenPhase.PLAYING, "second")))
    expect("an earlier stop cannot cancel a later stream on the same peer", tickets.take(stopId, restarted, true, false) == null)
    expect("stopping an exact stream requires no projection or unlock and consumes the ticket once",
        tickets.take(stopId, playing, true, false) == stop && tickets.take(stopId, playing, true, false) == null)
    val grant = NotificationShare(a, "17")
    val casting = plan(screen = grant)
    val audio = plan(audio = grant)
    expect("screen and phone audio have fixed stop positions and replacement actions bind the active grant",
        casting[2] == ConnectionShortcut(ConnectionAction.STOP_SCREEN, listOf(a), "17") && casting[1].replaces == grant &&
        audio[1] == ConnectionShortcut(ConnectionAction.STOP_PHONE_AUDIO, listOf(a), "17") && audio[2].replaces == grant)
    val castTickets = tickets.publish(casting)
    val recast = plan(screen = grant.copy(grant = "18"))
    expect("a delayed stop or proposed switch cannot affect a new projection on the same session",
        tickets.take(castTickets.getValue(casting[2]), recast, true, false) == null &&
        tickets.take(castTickets.getValue(casting[1]), recast, false, true) == null)
    val reusableCast = connectionShortcuts(listOf(a), false, idle, true, screen = grant, playback = null, awaitingConsent = false, reusableProjection = true)
    val reusableAudio = connectionShortcuts(listOf(a), false, idle, true, screen = null, playback = grant, awaitingConsent = false, reusableProjection = true)
    val reusableBoth = connectionShortcuts(listOf(a), false, idle, true, screen = grant, playback = grant, awaitingConsent = false, reusableProjection = true)
    expect("reusable projection allows parallel screen and phone audio without replacement prompts",
        reusableCast[1].action == ConnectionAction.PHONE_AUDIO && reusableCast[1].replaces == null &&
        reusableAudio[2].action == ConnectionAction.SCREEN && reusableAudio[2].replaces == null &&
        reusableBoth[1].action == ConnectionAction.STOP_PHONE_AUDIO && reusableBoth[2].action == ConnectionAction.STOP_SCREEN)
    val standbyProjection = connectionShortcuts(listOf(a), false, idle, true, screen = null, playback = null,
        awaitingConsent = false, reusableProjection = true, idleProjection = true)
    expect("idle kept-alive projection exposes a background-safe revoke action and reject stays service-side",
        standbyProjection.any { it.action == ConnectionAction.REVOKE_PROJECTION && it.runsInService } &&
        ConnectionShortcut(ConnectionAction.REVOKE_PROJECTION).runsInService &&
        ConnectionShortcut(ConnectionAction.REJECT_SHARING).runsInService &&
        ConnectionShortcut(ConnectionAction.STOP_REMOTE_INPUT).runsInService)
    val departed = tickets.publish(first)
    tickets.publish(plan(emptyList()))
    expect("disconnection and service replacement invalidate earlier actions", tickets.take(departed.getValue(start), first, false, true) == null &&
        ConnectionActionTickets().take(oldId, first, false, true) == null)
    expect("pending local approval has a foreground entry and cannot silently start another projection",
        plan(consent = true).map { it.action } == listOf(ConnectionAction.LISTEN, ConnectionAction.OPEN_PC))
    checkLocalCopyNotificationActions()
    checkRepeatedVolumeKeys()
}

private fun checkLocalCopyNotificationActions() {
    val gain = LocalCopyGainRequests()
    val tickets = ConnectionActionTickets()
    fun shortcut(route: String = "first") = gain.muteChange()?.let {
        ConnectionShortcut(ConnectionAction.LOCAL_COPY_GAIN, request = route, localGain = it)
    }
    check(shortcut() == null)
    check(gain.confirm(LocalCopyGain()))
    val slider = checkNotNull(gain.request(37))
    check(shortcut() == null && gain.confirm(slider))
    val mute = checkNotNull(shortcut())
    check(mute.localGain == LocalCopyVolumeChange(slider, 0))
    val muteId = tickets.publish(listOf(mute)).getValue(mute)
    check(tickets.take(muteId, listOf(checkNotNull(shortcut("replacement"))), true, false) == null)
    check(tickets.take(muteId, listOf(mute), true, false) == mute && tickets.take(muteId, listOf(mute), true, false) == null)
    val silent = checkNotNull(gain.request(0))
    check(shortcut() == null && gain.confirm(silent))
    val unmute = checkNotNull(shortcut())
    check(unmute.localGain == LocalCopyVolumeChange(silent, 37))
    val unmuteId = tickets.publish(listOf(unmute)).getValue(unmute)
    val restored = checkNotNull(gain.request(37))
    check(gain.confirm(restored))
    val mutedAgain = checkNotNull(gain.request(0))
    check(gain.confirm(mutedAgain) && tickets.take(unmuteId, listOf(checkNotNull(shortcut())), true, false) == null)
    check(LocalCopyGainRequests().muteChange() == null)
}

private fun checkRepeatedVolumeKeys() {
    val gain = LocalCopyGainRequests()
    check(gain.stepTarget(true) == null)
    check(gain.confirm(LocalCopyGain()))
    check(gain.confirm(checkNotNull(gain.request(37))))
    val down = ConnectionShortcut(ConnectionAction.LOCAL_COPY_DECREASE, request = "copy-1")
    val up = ConnectionShortcut(ConnectionAction.LOCAL_COPY_INCREASE, request = "copy-1")
    val keys = listOf(down, up)
    val tickets = ConnectionActionTickets()
    val ids = tickets.publish(keys)
    val written = mutableListOf<LocalCopyGain>()
    fun press(key: ConnectionShortcut) {
        val action = tickets.take(ids.getValue(key), keys, service = true, foregroundUnlocked = false)
        check(action == key)
        gain.stepTarget(action == up)?.let { target -> gain.request(target)?.let(written::add) }
    }
    fun play(percent: Int) {
        val next = written.single()
        written.clear()
        check(next.percent == percent && gain.confirm(next))
        gain.takeQueued()?.let { target -> written.add(checkNotNull(gain.request(target))) }
    }
    repeat(3) { press(up) }
    check(gain.muteChange() == null && tickets.publish(keys) == ids)
    play(47)
    play(67)
    check(gain.muteChange()?.from?.percent == 67 && written.isEmpty())
    press(down); press(down); press(up)
    play(57)
    check(written.isEmpty())
    press(up); press(down)
    play(67); play(57)
    repeat(12) { press(up) }
    play(67); play(100)
    press(up)
    check(written.isEmpty())
    repeat(13) { press(down) }
    play(90); play(0)
    press(down)
    check(written.isEmpty() && gain.muteChange()?.toPercent == 90)
    press(up); press(down)
    play(10); play(0)
    check(written.isEmpty() && gain.muteChange()?.toPercent == 10)
    check(tickets.take(ids.getValue(up), keys, service = false, foregroundUnlocked = true) == null)
    val replacement = keys.map { it.copy(request = "copy-2") }
    check(tickets.take(ids.getValue(up), replacement, true, false) == null)
    tickets.publish(emptyList())
    check(tickets.publish(replacement).values.none { it in ids.values } && tickets.take(ids.getValue(down), replacement, true, false) == null)
    println("PASS repeated and opposite notification keys accumulate, clamp, preserve confirmed mute restore and expire with the copy")
}
