package com.sybi.mosi.network

import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient

/**
 * Niega el texto plano a un cliente que habla con internet.
 *
 * La mitad declarativa de la politica vive en res/xml/network_security_config.xml,
 * pero alli hay que nombrar cada dominio uno por uno: un servicio nuevo que nadie
 * anada a ese archivo quedaria sin proteger. Esto es la otra mitad, la que no hay
 * que mantener. Un cliente construido sin ConnectionSpec.CLEARTEXT no sabe hablar
 * sin cifrar, asi que rechaza cualquier URL en claro sea cual sea el host.
 *
 * Importa sobre todo por lo que no se ve: la negativa alcanza tambien a las
 * redirecciones. Un servidor que conteste con un salto a http:// no consigue que
 * la peticion se repita en claro; la llamada falla con UnknownServiceException, que
 * es justo lo que se quiere que pase.
 *
 * Se queda MODERN_TLS (TLS 1.2 y 1.3) y no RESTRICTED_TLS. El segundo exige
 * tambien un conjunto corto de cifrados, y en los equipos mas viejos del parque,
 * que arrancan en Android 7.1, eso puede dejar fuera a un servidor que hoy
 * funciona. Lo que se persigue aqui es que nada viaje legible, no imponer la
 * criptografia mas estricta posible.
 *
 * No usar en los clientes del enlace local (VideoLoop, impresora IPP): esos hablan
 * sin cifrar porque el aparato del otro lado no sabe hacer otra cosa.
 */
fun OkHttpClient.Builder.soloCifrado(): OkHttpClient.Builder =
    connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
