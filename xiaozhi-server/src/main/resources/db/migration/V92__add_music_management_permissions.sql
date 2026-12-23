-- 音乐管理菜单与接口权限（仅管理员角色可见可用）

INSERT INTO `sys_permission` (`parentId`, `name`, `permissionKey`, `permissionType`, `path`, `component`, `icon`, `sort`, `visible`, `status`)
VALUES (NULL, '音乐管理', 'system:music', 'menu', '/music', 'page/Music', 'audio', 10, '1', '1');

-- 音乐管理 API 子权限（挂在 system:music 下）
INSERT INTO `sys_permission` (`parentId`, `name`, `permissionKey`, `permissionType`, `path`, `component`, `icon`, `sort`, `visible`, `status`)
SELECT permissionId, '音乐曲库查询', 'system:music:api:list', 'api', NULL, NULL, NULL, 1, '0', '1'
FROM `sys_permission` WHERE `permissionKey` = 'system:music';

INSERT INTO `sys_permission` (`parentId`, `name`, `permissionKey`, `permissionType`, `path`, `component`, `icon`, `sort`, `visible`, `status`)
SELECT permissionId, '音乐文件上传', 'system:music:api:upload', 'api', NULL, NULL, NULL, 2, '0', '1'
FROM `sys_permission` WHERE `permissionKey` = 'system:music';

INSERT INTO `sys_permission` (`parentId`, `name`, `permissionKey`, `permissionType`, `path`, `component`, `icon`, `sort`, `visible`, `status`)
SELECT permissionId, '音乐删除', 'system:music:api:delete', 'api', NULL, NULL, NULL, 3, '0', '1'
FROM `sys_permission` WHERE `permissionKey` = 'system:music';

INSERT INTO `sys_permission` (`parentId`, `name`, `permissionKey`, `permissionType`, `path`, `component`, `icon`, `sort`, `visible`, `status`)
SELECT permissionId, '歌单保存', 'system:music:api:playlist', 'api', NULL, NULL, NULL, 4, '0', '1'
FROM `sys_permission` WHERE `permissionKey` = 'system:music';

INSERT INTO `sys_permission` (`parentId`, `name`, `permissionKey`, `permissionType`, `path`, `component`, `icon`, `sort`, `visible`, `status`)
SELECT permissionId, '在线音乐搜索', 'system:music:api:online:search', 'api', NULL, NULL, NULL, 5, '0', '1'
FROM `sys_permission` WHERE `permissionKey` = 'system:music';

INSERT INTO `sys_permission` (`parentId`, `name`, `permissionKey`, `permissionType`, `path`, `component`, `icon`, `sort`, `visible`, `status`)
SELECT permissionId, '在线音乐下载', 'system:music:api:online:download', 'api', NULL, NULL, NULL, 6, '0', '1'
FROM `sys_permission` WHERE `permissionKey` = 'system:music';

-- 管理员角色自动授予音乐管理所有权限
INSERT INTO `sys_auth_role_permission` (`authRoleId`, `permissionId`)
SELECT 1, permissionId FROM `sys_permission`
WHERE `permissionKey` IN (
    'system:music',
    'system:music:api:list',
    'system:music:api:upload',
    'system:music:api:delete',
    'system:music:api:playlist',
    'system:music:api:online:search',
    'system:music:api:online:download'
)
AND permissionId NOT IN (SELECT permissionId FROM `sys_auth_role_permission` WHERE `authRoleId` = 1);
