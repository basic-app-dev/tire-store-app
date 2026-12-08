return function(_, ctx)
    local core = require('apisix.core')
    local policy = __EDGE_POLICY__

    local function deny()
        ngx.header['WWW-Authenticate'] = 'Bearer error="invalid_token"'
        return core.response.exit(401, {message = 'Unauthorized'})
    end

    local method, path = ngx.req.get_method(), ngx.var.uri
    for _, route in ipairs(policy.public_routes) do
        if method == route.method and ngx.re.find(path, route.pattern, 'jo') then
            return
        end
    end

    local header = core.request.header(ctx, 'Authorization')
    if type(header) ~= 'string' or #header > 16384 then return deny() end

    local scheme, token = header:match('^(%S+)%s+(%S+)$')
    if not scheme or scheme:lower() ~= 'bearer' then return deny() end

    local jwt = require('resty.jwt'):load_jwt(token)
    if not jwt.valid or type(jwt.payload) ~= 'table' or
       type(jwt.header) ~= 'table' or jwt.header.alg ~= 'RS256' then
        return deny()
    end

    -- Unverified issuer is ONLY an allowlist lookup, never a network URL.
    local issuer = jwt.payload.iss
    local trusted = type(issuer) == 'string' and policy.issuers[issuer]
    if not trusted then return deny() end

    local ok, claims, err = pcall(require('resty.openidc').jwt_verify, token, {
        discovery = {issuer = issuer, jwks_uri = trusted.jwks_uri},
        ssl_verify = true,
        token_signing_alg_values_expected = {'RS256'},
        accept_none_alg = false,
        accept_unsupported_alg = false,
        iat_slack = 0,
        timeout = 3000,
        cache_segment = 'tire245:' .. issuer,
        jwt_verification_cache_ignore = true,
        jwk_expires_in = 300
    })

    if not ok or err or type(claims) ~= 'table' then return deny() end
    local now = ngx.time()

    if claims.iss ~= issuer or type(claims.exp) ~= 'number' or claims.exp <= now or
       (claims.nbf ~= nil and (type(claims.nbf) ~= 'number' or claims.nbf > now)) then
        return deny()
    end

    local valid_audience = claims.aud == policy.audience
    if type(claims.aud) == 'table' then
        for _, audience in ipairs(claims.aud) do
            if audience == policy.audience then valid_audience = true end
        end
    end
    
    if not valid_audience then return deny() end
end
