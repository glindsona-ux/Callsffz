package __PACOTE__

/**
 * Dados que o site (dentro do app) deixa guardados enquanto você está numa call, para o serviço nativo poder
 * "assumir" a call quando o app for minimizado/fechado: endereço + chave de entrada (token) + se o microfone está ligado.
 * Vive só na memória do processo principal.
 */
object VozReserva {
    @Volatile var ativa = false      // o site está numa call agora
    @Volatile var url = ""
    @Volatile var token = ""
    @Volatile var mic = false
    fun pronta() = ativa && url.isNotEmpty() && token.isNotEmpty()
    fun limpar() { ativa = false; url = ""; token = ""; mic = false }
}
