/** 音乐管理相关类型 */

export interface SongInfo {
  fileName: string
  title: string
  artist: string
  sizeBytes: number
  modifiedAt: number
  hasLyrics: boolean
  inPlaylist: boolean
}

export interface MusicLibraryResp {
  songs: SongInfo[]
  playlist: string[]
  onlineEnabled: boolean
}

export interface OnlineSong {
  id: string
  source: string
  title: string
  artist: string
  album: string
  durationMs: number
}

export interface MusicOnlineSearchResp {
  enabled: boolean
  provider: string
  items: OnlineSong[]
}
