package zone.hory.spotlight.platform

import zone.hory.spotlight.commands.registerClipboardHistory
import zone.hory.spotlight.commands.registerSession
import zone.hory.spotlight.commands.registerNotifications
import zone.hory.spotlight.commands.registerLook
import zone.hory.spotlight.commands.registerTasks
import zone.hory.spotlight.commands.registerAbout
import zone.hory.spotlight.commands.registerHeads
import zone.hory.spotlight.commands.registerCustomEnchantments
import zone.hory.spotlight.commands.registerKits
import zone.hory.spotlight.commands.registerClientChest
import zone.hory.spotlight.commands.registerItemArchive
import zone.hory.spotlight.commands.registerMods
import zone.hory.spotlight.commands.registerWiki
import zone.hory.spotlight.commands.registerChat
import zone.hory.spotlight.commands.registerEmoji


import zone.hory.spotlight.commands.registerUnbreakable

import zone.hory.spotlight.commands.registerFov
import zone.hory.spotlight.commands.registerGamma
import zone.hory.spotlight.commands.registerEntities
import zone.hory.spotlight.commands.registerBlocks
import zone.hory.spotlight.commands.registerTeleport
import zone.hory.spotlight.commands.registerLocationSync
import zone.hory.spotlight.commands.registerLocation
import zone.hory.spotlight.commands.registerCopyItem
import zone.hory.spotlight.commands.registerGive
import zone.hory.spotlight.commands.registerInventory
import zone.hory.spotlight.commands.registerCoordinates
import zone.hory.spotlight.commands.registerSeed
import zone.hory.spotlight.commands.registerUuid
import zone.hory.spotlight.commands.registerGamemode
import zone.hory.spotlight.commands.registerPing

import zone.hory.spotlight.commands.registerSettings
import zone.hory.spotlight.commands.registerCatalog
import zone.hory.spotlight.commands.registerLight
import zone.hory.spotlight.commands.registerBiome
import zone.hory.spotlight.commands.registerMoonPhase

import zone.hory.spotlight.commands.registerSmeltTime
import zone.hory.spotlight.commands.registerLocalDifficulty
import zone.hory.spotlight.commands.registerChunk
import zone.hory.spotlight.commands.registerDimension
import zone.hory.spotlight.commands.registerWorldTime
import zone.hory.spotlight.commands.registerSnake
import zone.hory.spotlight.commands.registerDino
import zone.hory.spotlight.commands.register2048
import zone.hory.spotlight.commands.registerTetris
import zone.hory.spotlight.commands.registerBanner
import zone.hory.spotlight.commands.registerHeightmap
import zone.hory.spotlight.commands.registerFacing
import zone.hory.spotlight.commands.registerPosition
import zone.hory.spotlight.commands.registerFps
import zone.hory.spotlight.commands.registerMemory
import zone.hory.spotlight.commands.registerPlayerInfo
import zone.hory.spotlight.commands.registerTargetBlock
import zone.hory.spotlight.commands.registerTargetEntity
import zone.hory.spotlight.commands.registerEffects
import zone.hory.spotlight.commands.registerConnection
import zone.hory.spotlight.commands.registerPlugins
import zone.hory.spotlight.commands.registerText
import zone.hory.spotlight.commands.registerFill
import zone.hory.spotlight.commands.registerClone
import zone.hory.spotlight.commands.registerRecipes
import zone.hory.spotlight.commands.registerSounds
import zone.hory.spotlight.commands.registerMusic
import zone.hory.spotlight.commands.registerCurrentSong
import zone.hory.spotlight.commands.registerThemes

internal fun registerBuiltIns() {
    zone.hory.spotlight.commands.registerQuickTools()
    zone.hory.spotlight.commands.registerClocks()
    zone.hory.spotlight.commands.registerContextTools()
    zone.hory.spotlight.commands.registerDeveloperTools()
    zone.hory.spotlight.commands.registerDiagnostics()

    zone.hory.spotlight.commands.registerLocalUtilities()
    registerSession()
    registerClipboardHistory()
    registerNotifications()
    registerAbout()
    registerTasks()
    registerLook()
    registerFov()
    registerGamma()
    registerEntities()
    registerBlocks()
    registerTeleport()
    registerLocationSync()
    registerLocation()
    registerCopyItem()
    registerGive()
    registerInventory()
    registerCoordinates()
    registerSeed()
    registerUuid()
    registerPing()

    registerGamemode()
    registerSettings()
    registerCatalog()
    registerLight()
    registerBiome()
    registerMoonPhase()
    registerLocalDifficulty()

    registerSmeltTime()
    registerChunk()
    registerDimension()
    registerWorldTime()
    registerHeightmap()
    registerFacing()
    registerPosition()
    registerFps()
    registerMemory()
    registerPlayerInfo()
    registerTargetBlock()
    registerTargetEntity()
    registerEffects()
    registerConnection()
    registerPlugins()
    registerText()
    registerFill()
    registerClone()
    registerSnake()
    registerDino()
    register2048()
    registerTetris()
    registerBanner()
    registerRecipes()
    registerSounds()
    registerMusic()
    registerCurrentSong()
    registerThemes()
    registerUnbreakable()
    registerKits()
    registerClientChest()
    registerItemArchive()
    registerMods()
    registerWiki()
    registerChat()
    registerEmoji()

    registerHeads()
    registerCustomEnchantments()
}
