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

    -- Exact external audience: never accept a token also addressed to an internal service.
    local valid_audience = claims.aud == policy.audience
    if type(claims.aud) == 'table' then
        valid_audience = #claims.aud == 1 and claims.aud[1] == policy.audience
        for key, _ in pairs(claims.aud) do
            if key ~= 1 then valid_audience = false end
        end
    end
    if not valid_audience then return deny() end

    -- These claims are trusted only AFTER signature verification.
    if claims.credential_type ~= 'EXTERNAL_USER' or claims.typ ~= 'Bearer' then
        return deny()
    end
    local approved_client = false
    for _, client in ipairs(trusted.allowed_clients) do
        if claims.azp == client then approved_client = true end
    end
    if not approved_client then return deny() end
    for _, name in ipairs({'jti', 'sid'}) do
        if type(claims[name]) ~= 'string' or not claims[name]:find('%S') then
            return deny()
        end
    end
    if type(claims.iat) ~= 'number' or claims.iat % 1 ~= 0 or
       claims.exp % 1 ~= 0 or claims.iat < 0 or
       claims.iat > now + policy.clock_skew_seconds or claims.exp <= claims.iat or
       claims.exp - claims.iat > policy.max_token_lifetime_seconds then
        return deny()
    end
end
