package com.ditchoom.websocket

internal actual fun newInflater(): WsInflater = ZlibInflater()
