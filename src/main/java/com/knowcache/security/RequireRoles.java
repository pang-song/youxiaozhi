package com.knowcache.security;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 方法/类级角色约束，由 security.RoleInterceptor 执行。
 * 例：@RequireRoles({"AGENT", "SUPERVISOR"})。
 *
 * 注意：security.AuthFilter 已按契约路径表做了一层角色校验（未写 controller 也生效）；
 * 本注解是 controller 层的第二道防线，两处允许集合必须一致，别写反了。
 */
@Target({ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
public @interface RequireRoles {

    String[] value();
}
