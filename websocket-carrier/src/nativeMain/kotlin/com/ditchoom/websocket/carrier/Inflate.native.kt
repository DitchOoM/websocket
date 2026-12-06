package com.ditchoom.websocket.carrier

internal actual fun newInflater(): WsInflater = ZlibInflater()
